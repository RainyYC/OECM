/*
 * NMLite — session
 * 会话仲裁器（§6.2 核心第 4 项 / §6.4 / §9.6）
 *
 * ============================================================================
 * 为什么这个模块必须存在（§6.2 原文，约束推理而非设计偏好）
 * ============================================================================
 * 若允许插件自建 SSH 连接，则 §9 的 NFR 会【同时】失效：
 *   - 单设备单会话复用无法保证
 *   - 串行化无法保证（两个插件同时打同一台 OXC 即触发 21001899）
 *   - 写审计必然漏（审计挂核心的写通道，插件自己发的 RPC 核心看不见）
 * 所以会话由核心开、由核心仲裁，插件在类型层面拿不到连接（§6.3 泄漏防线）。
 *
 * ============================================================================
 * 三条不变量（破坏任一条都【不会在本机报错】）
 * ============================================================================
 * I1. 每设备单会话复用：同一 [DeviceRef] 的所有 RPC 复用同一个会话对象。
 *     反复建链的代价在设备侧：会留下未释放的 candidate（§11 C3 未验证
 *     "断连后 candidate 是否保留"），且开销远大于复用。
 *
 * I2. 单设备严格串行：**任何时刻不得对同一 OXC 并发下发**（§6.4 原文）。
 *     违反的后果是设备端报「21001899 其他用户执行业务操作」（§4.6-5 实测：
 *     多会话并发写触发它）。⚠️ 本机测试【看不出】这个问题——两个并发请求会
 *     各自"成功"，只是结果错。故本不变量必须靠"执行区间不重叠"来断言，
 *     不能靠"结果正确"来断言。
 *
 * I3. 跨设备可并发：串行化的作用域【只有】单台设备。
 *     ⚠️ 这一条是 I2 断言的对照组：若把实现写成"全局串行"，I2 的断言照样绿。
 *        没有 I3 的断言，I2 就是一条假断言。
 *
 * ============================================================================
 * 并发模型（为什么是 Mutex + Semaphore 两层）
 * ============================================================================
 * - 每设备一把 [Mutex]：保证 I2。用 kotlinx Mutex 而非 synchronized，因为锁要
 *   跨越 suspend 点（RPC 本身是挂起函数），synchronized 会在挂起时锁住线程，
 *   把协程的并发优势吃掉，且可能造成线程饥饿。
 * - 全局 [Semaphore]：保证 §9.6 的"有界并发"。
 *   获取顺序固定为【先设备锁，后全局许可】，故不存在跨设备锁序死锁
 *   （每个任务只持有一把设备锁，设备锁之间无环）。
 *   ⚠️ 许可必须在【设备锁之内】获取：若反过来先拿许可再排队等设备锁，
 *      排队中的同设备任务会各占一个许可，N 个同设备请求就能把许可耗尽，
 *      于是"有界并发"变成"同设备请求饿死其它设备"——上限失效且症状是超时。
 */
package com.nmlite.session

import com.nmlite.plugin.Reply
import com.nmlite.plugin.Rpc
import com.nmlite.southbound.model.DeviceRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 一次 RPC 的调用凭证。
 *
 * ⚠️ §9.1：审计的 who = 发起方身份 + 会话 id + RPC message-id，
 *    **[messageId] 是三者之一，不可省**。只有会话 id 时，一次会话里的多个写
 *    无法区分；只有发起方时，长会话复用会掩盖具体是哪一次调用。
 *
 * ⚠️ messageId 由仲裁器在**发出前**分配（单调递增，从 1 开始），而不是让调用方
 *    自报——自报的 id 无法保证唯一，也无法保证与实际下发顺序一致，
 *    审计就失去了对账能力。
 */
data class SessionCall(
    val device: DeviceRef,
    val sessionId: String,
    val messageId: Long,
)

/** RPC 结果 + 调用凭证。写路径需要凭证做审计，故暴露给上层。 */
data class SessionRpcResult(
    val call: SessionCall,
    val reply: Reply,
)

/** 设备的运行期状态。[session] 为 null 表示尚未建链。 */
internal class DeviceState {
    val lock = Mutex()

    @Volatile
    var session: NetconfSession? = null

    /**
     * 当前会话最后一次被使用的**单调**时刻。
     *
     * ⚠️ 为什么不能从 [NetconfSession.lastUsedAt]（墙钟）现算：
     *    那样算出来的"年龄"恒为 0 —— 因为 age = now - lastUsedAt，而
     *    lastUsedAt 又是在每次成功 RPC 时设为 now 的，两者相减后
     *    再折回单调基准，得到的就是"此刻"，于是**永远判不出空闲**，
     *    会话永不重连。这是一个恒假判定，不会报错，只会表现为
     *    "设备踢掉会话后我们仍在复用死连接"。
     *    墙钟只用于对外展示（审计时间戳），空闲判定只用单调时钟。
     */
    @Volatile
    var lastUseNanos: Long = Long.MIN_VALUE

    /** 本设备上在飞的 RPC 数，用于自检串行是否真的生效。 */
    val inFlight = AtomicLong(0)

    /** 在飞峰值。正确实现下恒 ≤ 1（每设备），是 I2 的直接指标。 */
    val peak = AtomicLong(0)

    /** 累计建链次数，供测试断言"复用而非重建"。 */
    val opens = AtomicLong(0)

    /** 累计串行违规次数——非零即说明 I2 被破坏。 */
    val overlaps = AtomicLong(0)
}

/**
 * 会话仲裁器。线程/协程安全，所有对外方法均可从任意协程并发调用。
 *
 * @param factory 唯一建链入口（[SessionFactory]）。真实 SSH 属 P3/P5。
 * @param config 可调参数，见 [SessionConfig]（其中多项标注 [待验]）。
 * @param clock 墙上时钟，用于会话建立时刻与审计时间戳。
 * @param nanoTime 单调时钟，用于空闲判定。
 *   ⚠️ 空闲判定【必须】用单调时钟：墙上时钟会被 NTP 调整（§11 C4 提到设备
 *      时钟偏差未测），用 Instant 相减会在时钟回拨时算出负的空闲时长，
 *      于是永远不重连——表现为"运行很久后开始随机失败"。
 * @param mode 测试专用的退化开关，见 [SimulationMode]。
 */
class SessionArbiter(
    private val factory: SessionFactory,
    private val config: SessionConfig = SessionConfig.DEFAULT,
    private val clock: java.time.Clock = java.time.Clock.systemUTC(),
    private val nanoTime: () -> Long = System::nanoTime,
    private val mode: SimulationMode = SimulationMode.NORMAL,
) : AutoCloseable {

    private val devices = ConcurrentHashMap<DeviceRef, DeviceState>()
    private val permits = Semaphore(config.maxConcurrent)
    private val messageIds = AtomicLong(0)

    /** 全局建链计数（跨设备累计）。 */
    val openCount: Long get() = devices.values.sumOf { it.opens.get() }

    /** 全局串行违规计数。**正确实现下恒为 0**；非零表示 I2 被破坏。 */
    val serializationViolations: Long get() = devices.values.sumOf { it.overlaps.get() }

    /** 当前活跃设备数。 */
    val deviceCount: Int get() = devices.size

    /** 某设备当前在飞 RPC 数。 */
    fun inFlight(device: DeviceRef): Long = devices[device]?.inFlight?.get() ?: 0

    /** 某设备观测到的在飞峰值。正确实现下恒 ≤ 1。 */
    fun peakInFlight(device: DeviceRef): Long = devices[device]?.peak?.get() ?: 0

    /** 某设备累计建链次数。复用生效时应恒为 1。 */
    fun openCountOf(device: DeviceRef): Long = devices[device]?.opens?.get() ?: 0

    /**
     * 当前会话 id（无会话时为 null）。
     *
     * ⚠️ 供 §9.1 的审计取 who 的会话字段，以及受管会话门面取 sessionId
     *    （契约要求 sessionId 必须可读且能被审计取到）。
     */
    fun currentSessionId(device: DeviceRef): String? = devices[device]?.session?.sessionId

    /**
     * 当前会话对象。**仅测试用**——断言"同一设备多次 RPC 复用同一会话对象"
     * 必须断言【身份】而非只断言成功，否则"每次重建"的实现也会绿。
     */
    internal fun currentSessionForTest(device: DeviceRef): NetconfSession? = devices[device]?.session

    /**
     * 对某设备发起一次 RPC。**这是唯一的下发入口。**
     *
     * 语义：
     *  - 同一设备严格排队（I2），跨设备并行（I3），全局在飞数 ≤ maxConcurrent
     *  - 复用既有会话（I1）；空闲超时或会话已死时重建
     *  - 超时/失败：关闭该设备的会话（不留半开连接），异常向上抛
     *
     * ⚠️ **一台设备的失败不影响其它设备**（§9.6「单设备失败降级」）：
     *    异常只在自身的设备锁内抛出，不触碰任何全局状态（不关别人的会话、
     *    不动全局计数）。故调用方对每台设备各自 try/catch 即得到降级行为，
     *    [rpcOrNull] 提供了直接可用的封装。
     */
    suspend fun rpc(device: DeviceRef, request: Rpc): SessionRpcResult {
        val state = stateOf(device)
        // ⚠️ 变异验证路径（仅测试构造）：跳过设备锁，让"串行"断言有机会变红，
        //    见 [SimulationMode]。两条路径必须共用 [body]，否则会出现
        //    "实现被改坏、但测试走的是另一条分支"的自欺——那种情况下断言
        //    红不红都不说明问题。
        if (mode == SimulationMode.BROKEN_PER_DEVICE_LOCK) return body(device, state, request)
        return state.lock.withLock { body(device, state, request) }
    }

    /** [rpc] 的实体。**不持锁**，是否加锁由 [rpc] 决定（见 [SimulationMode]）。 */
    private suspend fun body(device: DeviceRef, state: DeviceState, request: Rpc): SessionRpcResult =
        permits.withPermit {
            val started = state.inFlight.incrementAndGet()
            state.peak.accumulateAndGet(started, ::maxOf)
            // ⚠️ 自检：同设备并发进入即违反 I2。这里【记录】而非抛异常——
            //    这条防线的作用是让测试与生产监控看得见，不是运行时纠正
            //    （纠正会把并发静默变成串行，反而把设计缺陷藏起来）。
            if (started > 1) state.overlaps.incrementAndGet()
            try {
                val session = acquire(device, state)
                val messageId = messageIds.incrementAndGet()
                val reply = withTimeout(config.requestTimeout.toMillis()) {
                    session.rpc(request)
                }
                // ⚠️ 两个时间戳各有用途，都要更新：
                //    lastUsedAt（墙钟）供审计与展示；lastUseNanos（单调）供空闲判定。
                session.lastUsedAt = clock.instant()
                state.lastUseNanos = nanoTime()
                SessionRpcResult(SessionCall(device, session.sessionId, messageId), reply)
            } catch (e: Throwable) {
                // ⚠️ 失败即弃会话：设备侧可能处于半开状态。半开会话上继续下发，
                //    失败会以"下一次调用报错"的形式出现，排查成本极高。
                //    宁可多一次建链，也不要留一个状态未知的连接。
                discard(device, state)
                throw e
            } finally {
                state.inFlight.decrementAndGet()
            }
        }

    /**
     * 降级版：[rpc] 的失败返回 null，不抛异常。
     *
     * ⚠️ 用途是"一台设备不可达不得影响其它设备"（§9.6）——批量巡检应逐设备调用
     *    本方法，而不是让第一个失败中止整轮。
     * ⚠️ **但 CancellationException 必须继续抛**：协程取消不是设备故障，
     *    吞掉它会让取消语义失效（长任务取消不掉，表现为"任务停不下来"）。
     */
    suspend fun rpcOrNull(device: DeviceRef, request: Rpc): SessionRpcResult? =
        try {
            rpc(device, request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            null
        }

    /**
     * 取得该设备满足条件的会话，必要时重建。
     *
     * ⚠️ 调用时必须已持有该设备的锁。
     *
     * 重建的两种触发条件：
     *  1. 会话已不可用（[NetconfSession.isOpen] = false）
     *  2. 空闲超过 [SessionConfig.idleTimeout]（§9.6「空闲重连」）
     *
     * ⚠️ 条件 2 的阈值是 **[待验]**（§11 C1）。故本方法刻意写得与阈值无关——
     *    若真机上设备 30 秒就踢会话，把配置调小即可，逻辑不动。
     */
    private suspend fun acquire(device: DeviceRef, state: DeviceState): NetconfSession {
        val existing = state.session
        if (existing != null && existing.isOpen && !isIdle(state)) return existing
        if (existing != null) {
            // 先关再建，避免旧连接泄漏（fd 泄漏不会报错，只会耗尽句柄）。
            closeQuietly(existing)
            state.session = null
        }
        val fresh = factory.open(device)
        state.opens.incrementAndGet()
        state.session = fresh
        // 新建的会话视为"刚用过"，否则下一次调用会立刻判为空闲而再建一次。
        state.lastUseNanos = nanoTime()
        return fresh
    }

    /**
     * 是否空闲超时。
     *
     * ⚠️ 只用单调时钟（[nanoTime]），**不碰墙钟**：墙钟会被 NTP 调整
     *    （§11 C4 提到设备时钟偏差未测），用墙钟相减会在回拨时得到负值，
     *    于是永远不重连 —— 表现为"运行很久后开始随机失败"。
     *    [DeviceState.lastUseNanos] 的初值是最小值，故从未使用过的会话
     *    （理论不可达：acquire 后立刻赋值）会被判为超时，这是安全的方向。
     */
    private fun isIdle(state: DeviceState): Boolean {
        val last = state.lastUseNanos
        if (last == Long.MIN_VALUE) return true
        return nanoTime() - last >= config.idleTimeout.toNanos()
    }

    private fun discard(device: DeviceRef, state: DeviceState) {
        val s = state.session ?: return
        state.session = null
        closeQuietly(s)
    }

    private fun closeQuietly(session: NetconfSession) {
        // ⚠️ 关闭失败不得掩盖原始异常：调用点通常正在处理一个更重要的错误
        //    （连接已断、RPC 超时），此时抛出 close 的异常会把根因替换掉。
        runCatching { session.close() }
    }

    private fun stateOf(device: DeviceRef): DeviceState =
        devices.computeIfAbsent(device) { DeviceState() }

    /** 主动关闭某设备的会话（供运维/停机路径）。幂等：未建链时无副作用。 */
    suspend fun closeDevice(device: DeviceRef) {
        val state = devices[device] ?: return
        state.lock.withLock { discard(device, state) }
    }

    /** 关闭全部会话（挂起版，供协程内调用）。 */
    suspend fun closeAll() {
        for ((device, state) in devices) {
            state.lock.withLock { discard(device, state) }
        }
    }

    /**
     * 整体关闭。同步接口，供 `use { }` / 停机钩子使用。
     *
     * ⚠️ 这里**不**用 runBlocking 走 [closeAll] 的挂起路径：在已持锁或已取消的
     *    协程里调用 runBlocking 会死锁或抛 IllegalStateException
     *    （"runBlocking is not allowed in a coroutine"）。
     *    停机路径必须无条件可用，故直接关底层连接。
     */
    override fun close() {
        for (state in devices.values) {
            state.session?.let { closeQuietly(it) }
            state.session = null
        }
        devices.clear()
    }
}

/** 供调用方区分"设备侧拒绝"与"我们没等到"。 */
class SessionTimeoutException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * ============================================================================
 * 测试专用的"退化模式"开关
 * ============================================================================
 * ⚠️ 为什么生产代码里要留一个默认关闭的开关 —— 这是**变异验证**的地基。
 *
 * 「单设备串行」这条断言有一个致命的失效方式：**它可能永远为真**。
 * 若测试的并发压力不够（比如协程其实是顺序启动的），一个把锁删掉的实现
 * 照样能通过断言 —— 断言绿了，但什么都没验证。
 *
 * 所以必须能【主动把实现改坏】并确认断言变红。在真实实现上做这件事需要手工
 * 改代码再还原（容易漏还原，且下一个人看不到证据）。用这个开关：
 *
 *   1. 以 [BROKEN_PER_DEVICE_LOCK] 构造仲裁器
 *   2. 断言"串行"必须【失败】（同一条断言在正常模式下必须通过）
 *   3. 同设备并发确实重叠、[SessionArbiter.serializationViolations] 非零
 *
 * 于是"这条断言有效"本身变成可回归的测试，而不是一次性的人工演练。
 * 开关默认关闭，且无 setter —— 生产构造点无法在运行期打开它。
 */
enum class SimulationMode {
    /** 正常语义。**唯一的默认值**。 */
    NORMAL,

    /**
     * 故意跳过每设备锁，退化为"同设备可并发"。
     * 仅用于验证串行断言能证伪（见类注释的变异验证流程）。
     */
    BROKEN_PER_DEVICE_LOCK,
}
