package com.oecm.host.schedule

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/** 一次设备操作的执行区间（纳秒，取自 System.nanoTime，只用于两两比较）。 */
data class DeviceSpan(
    val device: String,
    val jobId: String,
    val startNanos: Long,
    val endNanos: Long,
) {
    val durationNanos: Long get() = endNanos - startNanos

    fun overlapsWith(other: DeviceSpan): Boolean = startNanos < other.endNanos && other.startNanos < endNanos
}

/**
 * 重叠检测器。
 *
 * ⚠️ 单独抽出来是有理由的：本项目的纪律是"变异验证过的断言才算覆盖"。
 *    如果"两两不重叠"这个断言写错（例如恒返回空列表），那么无论实现是否并发，
 *    串行测试都会绿 —— 那种"永远通过的断言"比没有断言更坏（它制造虚假信心）。
 *    故 [_detector_self_test] 反过来喂它一对**确实重叠**的合成区间，要求它报出来。
 */
fun overlappingPairs(spans: List<DeviceSpan>): List<String> {
    val out = mutableListOf<String>()
    for (i in spans.indices) {
        for (j in i + 1 until spans.size) {
            if (spans[i].overlapsWith(spans[j])) out += "${spans[i]} 与 ${spans[j]} 重叠"
        }
    }
    return out
}

/**
 * 假 OXC —— 按 §6.4 的真机语义实现"禁止同轮并发操作同一台设备"：
 * 进入时在飞计数 >1 即抛出 21001899。
 *
 * ⚠️ 这不是"宽松的 Mock"：错误方向与真机一致。实现若并发下发同一设备，
 *    这里必须失败，而不会因为 Mock 宽容让并发实现也绿。
 *
 * @param enforceSerial 默认 true = 按 §6.4 拒绝并发（真实形态）。
 *        置 false 只用于验证**容量机制本身**（[ScheduleDeviceCapacityTest]
 *        要证明"容量为 N 时确实有 N 个在飞"）。它模拟的是 §11.3-C2 里
 *        **尚未探明**的那个假设——"读侧容忍并发"。
 *        ⚠️ 不要拿它当"设备允许并发"的结论：那需要设备侧证据，测试给不了。
 */
class FakeOxc(
    val deviceId: String,
    private val enforceSerial: Boolean = true,
) {
    private val inFlight = AtomicInteger(0)
    private val highWaterMark = AtomicInteger(0)
    private val recorded = ConcurrentLinkedQueue<DeviceSpan>()
    private val rejected = ConcurrentLinkedQueue<String>()

    fun maxInFlight(): Int = highWaterMark.get()

    fun spans(): List<DeviceSpan> = recorded.toList()

    fun rejections(): List<String> = rejected.toList()

    suspend fun execute(
        jobId: String,
        body: suspend () -> Unit,
    ) {
        val now = inFlight.incrementAndGet()
        highWaterMark.accumulateAndGet(now) { a, b -> maxOf(a, b) }
        if (enforceSerial && now > 1) {
            inFlight.decrementAndGet()
            rejected += jobId
            throw IllegalStateException("21001899 其他用户执行业务操作（job=$jobId）")
        }
        val start = System.nanoTime()
        try {
            body()
        } finally {
            recorded += DeviceSpan(deviceId, jobId, start, System.nanoTime())
            inFlight.decrementAndGet()
        }
    }
}

/**
 * 等到任务进入 [expected] 状态（有界等待）。
 *
 * ⚠️ 不用"sleep 一个拍脑袋的时长再断言"：那会引入"多久才够"的猜测，
 *    在慢机器上变成随机失败（或被误当成"实现错了"）。
 *    这里超时即失败，并把**实际停在哪个状态**写进消息 ——
 *    排查"没有按预期推进"时，最需要的信息就是它停在哪一步。
 */
suspend fun awaitState(
    job: Job,
    expected: JobState,
    timeoutMillis: Long = 5_000,
) {
    val reached =
        withTimeoutOrNull(timeoutMillis) {
            while (job.state != expected) {
                // 已到终态却还不是期望状态 → 不必等满超时，立刻失败并说明。
                if (job.state.isTerminal) return@withTimeoutOrNull false
                delay(2)
            }
            true
        }
    check(reached == true) {
        "$timeoutMillis ms 内未观察到任务 ${job.id} 进入 $expected（实际 ${job.state}，error=${job.error}）"
    }
}

/**
 * 跨设备会合点 —— 用来证明"同时真的有两个任务在执行"。
 *
 * ⚠️ 它**只观察、不修改** [inFlight]（这个区分是踩出来的：
 *    若会合点自己也自增计数，同一个任务就能把自己的计数顶到 target，
 *    于是"等对方"变成"等自己"，会合点形同虚设、计数也不再是"在飞任务数"）。
 *
 * 做法：调用方已把 [inFlight] 加一（代表"本任务正在执行"），此处有界等待它达到 target。
 *   - 若跨设备确实并行：计数同时达到 2，双方立刻通过（无固定 sleep 依赖）。
 *   - 若实现把不同设备也串起来：第一个任务等超时 → 抛错 → 该任务 FAILED → 断言失败。
 * 即"并行性"是被**构造出来**的，不是靠 sleep 撞运气撞出来的。
 */
suspend fun awaitInFlight(
    inFlight: AtomicInteger,
    target: Int,
    timeoutMillis: Long = 3000,
) {
    val met =
        withTimeoutOrNull(timeoutMillis) {
            while (inFlight.get() < target) delay(2)
            true
        }
    // ⚠️ 用普通异常而非 TimeoutCancellationException：
    //    后者属 CancellationException，会被 JobScheduler 记为 CANCELLED（协作式取消语义），
    //    并且会冒泡杀掉该设备的队列 worker —— 排查"并行没发生"时那是个误导性的现象。
    check(met != null) {
        "跨设备并行未观察到：${timeoutMillis}ms 内同时在飞的任务数始终 < $target（实现把不同设备也串起来了？）"
    }
}
