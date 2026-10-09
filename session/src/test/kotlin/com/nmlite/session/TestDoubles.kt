/*
 * NMLite — session (test)
 * 假会话与假设备（§5.1「无设备开发路径」）
 *
 * ⚠️ 这些 fake 【不是】为"让测试跑通"而存在的桩，它们是本模块唯一的验证载体：
 *    真实 SSH 属 P3/P5，故 §6.4 的串行约束、§4.6 的报文形态，
 *    在本阶段只能通过对 fake 的观测来验证。
 *
 * 因此 fake 必须**如实记录**它能记录的一切（执行区间、并发峰值、报文原文），
 * 而不是只返回一个成功。一个只返回成功的 fake 会让全部断言退化为
 * "函数被调用了"——那是这类测试最典型的失效方式。
 */
package com.nmlite.session

import com.nmlite.plugin.Reply
import com.nmlite.plugin.Rpc
import com.nmlite.southbound.model.DeviceRef
import kotlinx.coroutines.delay
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 一次调用的记录。
 *
 * ⚠️ [startNanos] / [endNanos] 是**串行断言的核心证据**：断言"执行区间不重叠"
 *    只能靠区间，不能靠结果。见 [FakeSession.intervalsOverlapWith]。
 */
data class CallRecord(
    val device: DeviceRef,
    val rpc: Rpc,
    val startNanos: Long,
    val endNanos: Long,
    val threadName: String,
) {
    val durationNanos: Long get() = endNanos - startNanos
}

/**
 * 假 NETCONF 会话。
 *
 * 能力：
 *  - 记录每次 RPC 的区间与报文
 *  - 可注入延迟（让并发窗口真实存在——没有延迟的并发是测不出来的）
 *  - 可注入失败（第 N 次调用失败 / 特定 label 失败）
 *  - 统计在飞峰值（同设备的并发直接证据）
 */
class FakeSession(
    override val device: DeviceRef,
    override val sessionId: String,
    /** 每次 RPC 的模拟耗时（毫秒）。**必须 > 0**，否则并发窗口不存在。 */
    private val latencyMillis: Long = 20,
) : NetconfSession {

    override val openedAt: Instant = Instant.now()

    @Volatile
    override var lastUsedAt: Instant = openedAt

    @Volatile
    override var isOpen: Boolean = true
        private set

    /** 关闭次数（用于断言"复用而非重建"时旧会话确实被关）。 */
    val closeCount = AtomicInteger(0)

    /** 本会话收到的全部 RPC。 */
    val calls: MutableList<CallRecord> = CopyOnWriteArrayList()

    /** 本会话内的在飞调用数与峰值——同设备串行的直接证据。 */
    val inFlight = AtomicInteger(0)
    val peakInFlight = AtomicInteger(0)

    /** 失败注入：label → 抛出的异常。 */
    var failOnLabel: String? = null

    /** 失败注入：从第几次调用开始抛异常（1 基）。0 = 不注入。 */
    @Volatile
    var failFromCall: Int = 0

    /** 失败注入：抛什么。 */
    var failure: () -> Throwable = { RuntimeException("模拟设备错误") }

    private val callSeq = AtomicInteger(0)

    /**
     * 模拟一次 RPC。
     *
     * ⚠️ 延迟用**挂起式** [kotlinx.coroutines.delay] 而非 `Thread.sleep`：
     *    阻塞式 sleep 在并发数超过 Dispatchers.IO 线程上限时会把"并发"退化成
     *    "排队"，于是同设备串行断言会假通过、跨设备并发对照断言会假失败。
     *    挂起式延迟不占用线程，并发压力真实反映到仲裁器上。
     */
    override suspend fun rpc(request: Rpc): Reply {
        val started = inFlight.incrementAndGet()
        peakInFlight.accumulateAndGet(started, ::maxOf)
        val startNanos = System.nanoTime()
        try {
            if (latencyMillis > 0) delay(latencyMillis)
            failOnLabel?.let { if (request.label == it) throw failure() }
            val n = callSeq.incrementAndGet()
            if (failFromCall > 0 && n >= failFromCall) throw failure()
            return Reply(xml = "<ok/>", elapsedMillis = latencyMillis)
        } finally {
            // ⚠️ 区间必须**无条件**记录（含失败路径）：失败的那次同样占用了设备，
            //    把它排除在区间之外会让"失败后立刻重试"造成的重叠看不见。
            calls.add(
                CallRecord(
                    device = device,
                    rpc = request,
                    startNanos = startNanos,
                    endNanos = System.nanoTime(),
                    threadName = Thread.currentThread().name,
                )
            )
            inFlight.decrementAndGet()
        }
    }

    override fun close() {
        closeCount.incrementAndGet()
        isOpen = false
    }

    /** 某 label 的 RPC 原文，按调用序。 */
    fun xmlsOf(label: String): List<String> = calls.filter { it.rpc.label == label }.map { it.rpc.xml }

    // ---- 区间重叠检测：串行断言的唯一有效证据 ----

    /**
     * 本会话内是否有两次调用区间重叠。
     *
     * ⚠️ 这是"串行"的**直接**证据，而不是间接推断：
     *    区间重叠意味着两个 RPC 同时在飞，而设备侧对同一 OXC 的并发下发
     *    正是 21001899 的触发条件（§4.6-5）。
     */
    fun hasOverlappingCalls(): Boolean {
        val sorted = calls.sortedBy { it.startNanos }
        for (i in 1 until sorted.size) {
            if (sorted[i].startNanos < sorted[i - 1].endNanos) return true
        }
        return false
    }

    /** 重叠对数（用于报告，不只是布尔）。 */
    fun overlapCount(): Int {
        val sorted = calls.sortedBy { it.startNanos }
        var n = 0
        for (i in 1 until sorted.size) {
            if (sorted[i].startNanos < sorted[i - 1].endNanos) n++
        }
        return n
    }
}

/**
 * 假会话工厂。
 *
 * ⚠️ 关键职责：**返回不同的对象实例**（每次 open 建一个新 [FakeSession]），
 *    否则"复用同一会话"这条断言会退化为恒真
 *    （拿到的永远是同一个对象，无论实现是否复用）。
 */
class FakeSessionFactory(
    private val latencyMillis: Long = 20,
) : SessionFactory {

    val opened: MutableList<FakeSession> = CopyOnWriteArrayList()

    /** 按设备统计建链次数。 */
    private val opensPerDevice = ConcurrentHashMap<DeviceRef, AtomicInteger>()

    /** 让指定设备的建链失败（验证"单设备失败降级"，§9.6）。 */
    val unreachable: MutableSet<DeviceRef> = ConcurrentHashMap.newKeySet()

    /** 让指定设备的**指定次**建链失败（1 基），用于"中途掉线"场景。 */
    val failOpenAt: MutableMap<DeviceRef, Int> = ConcurrentHashMap()

    override suspend fun open(device: DeviceRef): NetconfSession {
        if (device in unreachable) throw RuntimeException("设备不可达：$device")
        val n = opensPerDevice.computeIfAbsent(device) { AtomicInteger(0) }.incrementAndGet()
        failOpenAt[device]?.let { if (n >= it) throw RuntimeException("建链失败（注入，第 $n 次）：$device") }
        val s = FakeSession(device, sessionId = "sess-${device.opaqueId}-$n", latencyMillis = latencyMillis)
        opened.add(s)
        return s
    }

    fun openCountOf(device: DeviceRef): Int = opensPerDevice[device]?.get() ?: 0

    /** 全部已建立的会话。 */
    fun all(): List<FakeSession> = opened.toList()
}

/** 测试用设备引用。 */
fun dev(name: String): DeviceRef = DeviceRef(name)
