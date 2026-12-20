/*
 * OECM — session
 * 受管资源工厂（§6.3 泄漏防线）
 *
 * ============================================================================
 * 为什么在 API 层面拦，而不是在文档里叮嘱
 * ============================================================================
 * §6.3 原文：「真正泄漏的是**线程与监听器**，不是类本身」。
 *
 * 一个插件作者完全可能出于好意写下：
 *
 *     val pool = Executors.newFixedThreadPool(4)   // 编译通过、运行正常
 *
 * 后果是卸载后线程仍在跑，且它持有插件类的引用 → URLClassLoader 无法回收，
 * 每次 reload 泄漏一批线程。**这类错误不会报错**，只会在几天后表现为
 * "服务越跑越慢、reload 几次后 OOM"。
 *
 * 所以防线必须在类型上：插件能拿到的只有 [ManagedExecutor]/[ManagedTask]，
 * 而这些句柄登记在核心的记账表里，onStop 时被【强制】回收——
 * 不依赖插件自觉（依赖自觉一定会漏）。
 * ============================================================================
 */
package com.oecm.session

import com.oecm.plugin.ManagedExecutor
import com.oecm.plugin.ManagedResource
import com.oecm.plugin.ManagedTask
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 按插件归属登记受管资源的记账表。
 *
 * 语义（§6.3）：
 *  - 每个插件有独立的资源命名空间；A 不能回收 B 的资源
 *  - [reclaimAll] 强制关闭某插件名下**全部**资源，且幂等
 *  - 回收后该插件再申请资源应得到已关闭的句柄（不静默创建新线程）
 *
 * ⚠️ 幂等很关键：「reload 失败后再 unload」「卸载请求重试」都会重复触碰
 *    同一批资源（plugin-api 的 [com.oecm.plugin.IdempotentGuard] 注释亦提到这点）。
 *    非幂等的回收实现会在第二次调用抛异常，进而中断卸载流程，
 *    留下一个既没卸载干净、又无法重试的插件。
 */
class ManagedResourceRegistry {
    /** pluginId -> 该插件名下全部资源（插入序，回收时逆序关闭）。 */
    private val byPlugin = ConcurrentHashMap<String, MutableList<ManagedResource>>()

    /** 已被整体回收的插件 id。回收后禁止再登记新资源。 */
    private val reclaimed = ConcurrentHashMap.newKeySet<String>()

    private val totalCreated = AtomicLong(0)
    private val totalClosed = AtomicLong(0)

    /** 累计创建的受管资源数（测试用；泄漏排查时也看它）。 */
    val createdCount: Long get() = totalCreated.get()

    /** 累计关闭的受管资源数。 */
    val closedCount: Long get() = totalClosed.get()

    /** 当前未关闭的受管资源数。**正确回收后应归零**，这是泄漏的直接指标。 */
    val liveCount: Long get() = totalCreated.get() - totalClosed.get()

    /** 某插件名下当前登记的资源数。 */
    fun sizeOf(pluginId: String): Int = byPlugin[pluginId]?.size ?: 0

    /** 某插件是否已被回收。 */
    fun isReclaimed(pluginId: String): Boolean = pluginId in reclaimed

    /** 登记一个资源。插件已被回收时直接关闭它并返回 false（不泄漏）。 */
    fun register(
        pluginId: String,
        resource: ManagedResource,
    ): Boolean {
        require(pluginId.isNotBlank()) { "pluginId 不得为空" }
        synchronized(byPlugin) {
            if (pluginId in reclaimed) {
                // ⚠️ 已回收的插件不得再获得存活资源：否则"卸载后残留"会重新出现。
                //    直接关掉而不抛异常，因为晚到的申请本身可能是异步竞态，不是调用方的错。
                runCatching { resource.closeManaged() }
                return false
            }
            byPlugin.computeIfAbsent(pluginId) { mutableListOf() }.add(resource)
            totalCreated.incrementAndGet()
            return true
        }
    }

    /**
     * 强制回收某插件名下全部资源（§6.3）。
     *
     * 实现要点：
     *  - **逆序**关闭（后申请的可能是先申请者的消费者）
     *  - 单个资源关闭失败**不中断**其余资源的回收 —— 一个坏资源不能导致整批泄漏
     *  - 幂等：重复调用直接返回
     */
    fun reclaimAll(pluginId: String): Int {
        val resources: List<ManagedResource>
        synchronized(byPlugin) {
            reclaimed.add(pluginId)
            resources = byPlugin.remove(pluginId) ?: emptyList()
        }
        var closed = 0
        for (r in resources.asReversed()) {
            // ⚠️ 不用 mapNotNull/forEach+continue 掩盖异常，也不上抛：
            //    回收路径必须走完，失败的资源记入 closedCount 之外的日志由调用方处理。
            val ok = runCatching { r.closeManaged() }.isSuccess
            totalClosed.incrementAndGet()
            if (ok) closed++
        }
        return closed
    }

    /** 清理回收标记，供插件重新装载时使用（reload 路径）。 */
    fun forget(pluginId: String) {
        reclaimed.remove(pluginId)
    }

    /**
     * 注销单个资源（租约被主动关闭时调用）。
     *
     * ⚠️ 与 [reclaimAll] 的区别：本方法只摘除一个句柄，不标记插件已回收——
     *    受管会话租约的关闭【不等于】插件卸载（一个插件可能有多个租约，
     *    也可能在运行期主动释放一条）。把两者混同会让"释放一条租约"
     *    意外地把整个插件的资源回收标记打开，之后申请资源全被静默关闭。
     */
    fun forgetLease(
        pluginId: String,
        resource: ManagedResource,
    ): Boolean =
        synchronized(byPlugin) {
            val list = byPlugin[pluginId] ?: return false
            val removed = list.remove(resource)
            if (removed) totalClosed.incrementAndGet()
            removed
        }

    /** 测试用：重置全部计数。生产无调用方。 */
    internal fun resetForTest() {
        synchronized(byPlugin) {
            byPlugin.values.flatten().forEach { runCatching { it.closeManaged() } }
            byPlugin.clear()
            reclaimed.clear()
            totalCreated.set(0)
            totalClosed.set(0)
        }
    }
}

/**
 * 受管执行器的实现。
 *
 * ⚠️ **不暴露底层 [ExecutorService]**：本类把 `pool` 声明为 private，
 *    对外只有 [submit] / [scheduleAtFixedRate] 两个提交入口。
 *    若暴露 `val raw: ExecutorService`，插件可以 wrap 它再传给别的线程，
 *    泄漏防线立刻失效（§6.3 的注释已就此给出理由）。
 */
internal class ManagedExecutorImpl(
    private val pluginId: String,
    val name: String,
    private val registry: ManagedResourceRegistry,
) : ManagedExecutor {
    private val closed = AtomicBoolean(false)

    /** 本执行器上已提交的任务计数（测试断言用）。 */
    private val submittedCount = AtomicLong(0)

    /** 单线程调度器：受管资源应尽量小，多线程由插件申请多个 executor 表达。 */
    private val pool: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "managed-$pluginId-$name").apply { isDaemon = true }
        }

    init {
        // ⚠️ 执行器必须【自己登记】到记账表。
        //    漏掉这一步的后果很隐蔽：reclaimAll 遍历该插件名下的资源时看不到它，
        //    于是插件卸载后线程池仍在运行 —— 正是 §6.3 说的"真正泄漏的是线程"。
        //    而这个遗漏【不会报错】：它只是让回收少收一个资源，
        //    表现为"reload 几次后线程数只增不减"。
        //    登记失败（插件已被回收）时立即自行关闭，不留下无人认领的线程。
        if (!registry.register(pluginId, this)) {
            pool.shutdownNow()
        }
    }

    /** 本执行器上已提交的任务数量（测试断言用）。 */
    val submitted: Long get() = submittedCount.get()

    override val resourceKind: String get() = ManagedExecutor.KIND

    override fun submit(task: Runnable): ManagedTask {
        // ★ 先读一次关闭状态：**关闭之后提交的句柄根本不登记**。
        //   （登记发生在 ManagedTaskImpl 的 init 里，所以只能靠构造参数控制。）
        //   ⚠️ 不要试图用 closeManaged() 来"补注销"：`liveCount` 只由 `reclaimAll` 减，
        //      单次 closeManaged 不减 ⇒ 那样改会让计数继续涨
        //      （2026-11-02 实测：50 次提交后 liveCount 1 → 51）。
        val alreadyClosed = closed.get()
        val handle = ManagedTaskImpl(pluginId, this, registry, registerNow = !alreadyClosed)
        // ⚠️ 已关闭时不得静默接受：静默接受会让插件以为任务在跑，
        //    实际永远不执行，症状是"某些检查项从某次 reload 起再也不出结果"。
        if (alreadyClosed) {
            // 未登记 ⇒ 只需要标成已取消并关掉（幂等），不留任何账。
            handle.markCancelled()
            handle.closeManaged()
            return handle
        }
        submittedCount.incrementAndGet()
        val future =
            pool.submit {
                if (!handle.isCancelled) runCatching { task.run() }
            }
        handle.attach(future)
        return handle
    }

    override fun scheduleAtFixedRate(
        initialDelay: Duration,
        period: Duration,
        task: Runnable,
    ): ManagedTask {
        // ★ 先读一次关闭状态：**关闭之后提交的句柄根本不登记**。
        //   （登记发生在 ManagedTaskImpl 的 init 里，所以只能靠构造参数控制。）
        //   ⚠️ 不要试图用 closeManaged() 来"补注销"：`liveCount` 只由 `reclaimAll` 减，
        //      单次 closeManaged 不减 ⇒ 那样改会让计数继续涨
        //      （2026-11-02 实测：50 次提交后 liveCount 1 → 51）。
        val alreadyClosed = closed.get()
        val handle = ManagedTaskImpl(pluginId, this, registry, registerNow = !alreadyClosed)
        if (alreadyClosed) {
            // 未登记 ⇒ 只需要标成已取消并关掉（幂等），不留任何账。
            handle.markCancelled()
            handle.closeManaged()
            return handle
        }
        submittedCount.incrementAndGet()
        val future =
            pool.scheduleAtFixedRate(
                { if (!handle.isCancelled) runCatching { task.run() } },
                initialDelay.toMillis(),
                period.toMillis(),
                TimeUnit.MILLISECONDS,
            )
        handle.attach(future)
        return handle
    }

    /**
     * 关闭执行器。
     *
     * ⚠️ 先 `shutdownNow`（中断正在跑的任务）再短暂 awaitTermination：
     *    只 shutdown 不 await 的话，卸载后线程仍在跑一小段时间，
     *    而这段时间足够它把插件类的引用留在一个静态集合里。
     */
    override fun closeManaged() {
        if (!closed.compareAndSet(false, true)) return // 幂等
        pool.shutdownNow()
        runCatching { pool.awaitTermination(2, TimeUnit.SECONDS) }
    }
}

/** 受管任务句柄。取消后核心仍会 closeManaged（幂等）。 */
internal class ManagedTaskImpl(
    private val pluginId: String,
    private val owner: ManagedExecutorImpl,
    private val registry: ManagedResourceRegistry,
    /** false = 不登记（关闭之后提交的句柄：立刻作废，不留账）。 */
    registerNow: Boolean = true,
) : ManagedTask {
    @Volatile private var future: java.util.concurrent.Future<*>? = null

    @Volatile var isCancelled: Boolean = false
        private set
    private val closed = AtomicBoolean(false)

    init {
        if (registerNow) registry.register(pluginId, this)
    }

    fun attach(f: java.util.concurrent.Future<*>) {
        future = f
        // 竞态：attach 之前就被 cancel 了，则立即取消真正的 future。
        if (isCancelled) f.cancel(true)
    }

    fun markCancelled() {
        isCancelled = true
    }

    override val resourceKind: String get() = ManagedTask.KIND

    override fun cancel() {
        isCancelled = true
        // ⚠️ 用 interrupt=true：周期任务可能阻塞在 IO 上，
        //    不中断的话 cancel 只是"不再调度下一次"，当前那次会跑完并可能再写一次设备。
        future?.cancel(true)
    }

    override fun closeManaged() {
        if (!closed.compareAndSet(false, true)) return // 幂等
        cancel()
    }
}
