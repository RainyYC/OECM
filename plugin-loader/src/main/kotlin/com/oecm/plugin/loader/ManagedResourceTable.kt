/*
 * OECM — plugin-loader
 * 受管资源登记表（§6.3 泄漏防线的核心实现）
 *
 * ⚠️⚠️ 【这是本模块最要紧的一处，值得把理由写全】
 *
 * §6.3 原文：
 *   「泄漏防线（API 层面，不靠文档叮嘱）：CoreContext 只暴露受管资源工厂……
 *    onStop 时核心强制回收该插件名下全部受管资源。
 *    真正泄漏的是线程与监听器，不是类本身。」
 *
 * 这段话里有两个容易被做错的判断，本文件分别处理：
 *
 * 【判断一：为什么必须是"核心强制回收"，而不能靠插件自觉】
 *   "靠插件自觉"的意思是：文档写一句"请在你的 onStop 里关掉线程池"。
 *   它一定会漏，原因不是插件作者不认真：
 *     - onStart 里申请了两样、onStop 里只关了一样（漏的那个没有任何报错）
 *     - onStart 中途抛异常，于是"申请第二样"之后的清理代码从未被执行
 *     - 申请发生在回调里（事件驱动），作者根本没意识到它申请了资源
 *   而漏掉的线程持有插件类的引用 → URLClassLoader 永远无法回收 →
 *   每次 reload 泄漏一批线程 + 一份类。**症状要几天后才显现，且没有报错。**
 *   所以正确做法是让插件**在类型上就无法持有裸资源**（plugin-api 已做到），
 *   再让核心在 onStop 时按登记表**无条件回收**（本文件就是这张表）。
 *
 * 【判断二：为什么所有资源类型要用**同一张表**，而不是每类一份】
 *   Lead 在补 ManagedWatchService 时特意提醒："ManagedWatch 与 ManagedTask 应当
 *   走同一套登记表，不要为每种资源各写一套回收逻辑（容易漏掉一种，
 *   而漏掉的那种就是泄漏）。"
 *
 *   这条对。而且理由比"少写代码"更硬：**分散的回收逻辑会各自演化**。
 *   今天五类资源齐全，明天某个模块加第六类受管资源，只会更新它自己那份逻辑；
 *   于是"onStop 回收全部"这句话从**实现不变量**退化成**五处需要同时正确的约定**。
 *   本表用统一的 [ResourceEntry] 表示所有类型，回收只有一条路径（[releaseAll]），
 *   新增资源类型只需实现 [ManagedResource]，不需要碰回收逻辑。
 *
 * ⚠️ 【回收顺序：先取消任务/Watch，再关宿主】
 *   ManagedTask 与 ManagedWatch 是**挂在**执行器/WatchService 上的句柄。
 *   先关宿主会让取消句柄变成对已关闭对象的操作（虽然幂等，但顺序错了会掩盖
 *   真实错误，比如"任务在宿主关闭后抛异常"）。故 [releaseAll] 显式分两轮：
 *   第一轮取消所有叶子句柄，第二轮关闭所有宿主资源。
 *
 * ⚠️ 【幂等是硬要求】plugin-api 的 IdempotentGuard 注释指出：
 *   "卸载路径必须幂等，因为 reload 失败后再 unload、卸载请求重试都会重复触碰同一资源"。
 *   故每个包装类的 closeManaged 都走 runOnce，且插件自己调用 cancel()/close() 后
 *   核心再回收也不得抛异常。
 */
package com.oecm.plugin.loader

import com.oecm.plugin.ManagedExecutor
import com.oecm.plugin.ManagedResource
import com.oecm.plugin.ManagedSession
import com.oecm.plugin.ManagedTask
import com.oecm.plugin.ManagedWatch
import com.oecm.plugin.ManagedWatchService
import java.nio.file.Path
import java.nio.file.WatchEvent
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 登记表里的一条记录。
 *
 * @param pluginId 归属插件。**这是登记表的全部意义**：回收时按它筛选。
 * @param kind 资源种类（取各接口的 `KIND` 常量），用于泄漏报告与诊断。
 * @param resource 资源本体。
 * @param leaf 是否为**叶子句柄**（ManagedTask / ManagedWatch）——
 *             叶子先回收，宿主后回收，理由见文件头。
 */
internal class ResourceEntry(
    val pluginId: String,
    val kind: String,
    val resource: ManagedResource,
    val leaf: Boolean,
)

/**
 * 按插件归属登记受管资源，并提供**唯一的**回收路径。
 *
 * ⚠️ 【线程安全】登记发生在插件回调线程（onStart），回收发生在 WatchService 线程
 *    或运维线程（unload）。两者会并发，故用 ConcurrentHashMap + 每条目幂等。
 */
internal class ManagedResourceTable {
    /** 插件 id → 该插件名下全部资源。用并发集合，因为登记/回收跨线程。 */
    private val byPlugin = ConcurrentHashMap<String, MutableList<ResourceEntry>>()

    /**
     * ⚠️ 【会话租约】同一设备会话可能被**多个插件**持有（§9.6 每设备单会话复用：
     *    session 模块对同一 DeviceRef 返回同一底层会话）。
     *    若插件 A 卸载时直接把会话关掉，插件 B 手里的会话就变成了死对象——
     *    而 B 完全无辜。故按 sessionId 计数，**最后一个持有者释放时才真正关闭**。
     *
     *    这是"复用"与"回收"两个要求的交汇点，也是最容易写错的地方：
     *    不复用 → 违反每设备单会话；不计数 → 卸载一个插件会打断另一个。
     */
    private val sessionLeases = ConcurrentHashMap<String, Int>()

    fun register(
        pluginId: String,
        kind: String,
        resource: ManagedResource,
        leaf: Boolean,
    ) {
        byPlugin
            .computeIfAbsent(pluginId) { java.util.Collections.synchronizedList(ArrayList()) }
            .add(ResourceEntry(pluginId, kind, resource, leaf))
    }

    /** 会话租约 +1。 */
    fun acquireSessionLease(sessionId: String) {
        sessionLeases.merge(sessionId, 1, Int::plus)
    }

    /**
     * 回收某插件名下全部资源，返回被回收的资源种类计数（供诊断/测试断言）。
     *
     * ⚠️ 【两轮回收，且单条失败不得中断整体】
     *   若第 3 条资源的 closeManaged 抛异常，剩下 7 条就不回收了——那等于
     *   一个插件的小 bug 造成了其余资源全泄漏。故每条独立 try/catch，
     *   失败收集进 [ReleaseReport.failures] 而不是向上抛。
     */
    fun releaseAll(pluginId: String): ReleaseReport {
        val entries = byPlugin.remove(pluginId) ?: return ReleaseReport(pluginId, emptyList(), emptyList())
        val failures = ArrayList<Pair<String, Throwable>>()
        val closed = ArrayList<String>()

        // 第一轮：叶子句柄（任务、watch）—— 它们挂在宿主上，必须先取消。
        for (e in entries.filter { it.leaf }) {
            closeQuietly(e, closed, failures)
        }
        // 第二轮：宿主资源（executor、watch-service）。
        for (e in entries.filterNot { it.leaf }) {
            closeQuietly(e, closed, failures)
        }
        return ReleaseReport(pluginId, closed, failures)
    }

    private fun closeQuietly(
        e: ResourceEntry,
        closed: MutableList<String>,
        failures: MutableList<Pair<String, Throwable>>,
    ) {
        try {
            // 会话走租约：可能是别插件还在用的同一对象。
            if (e.resource is ManagedSession) {
                val sid = e.resource.sessionId
                val remaining = sessionLeases.merge(sid, -1, Int::plus) ?: 0
                if (remaining > 0) {
                    // 仍有其它插件持有 → 不关，仅记录。
                    closed.add("${e.kind}(保留,租约=$remaining)")
                    return
                }
                sessionLeases.remove(sid)
            }
            e.resource.closeManaged()
            closed.add(e.kind)
        } catch (t: Throwable) {
            failures.add(e.kind to t)
        }
    }

    /** 装配期使用：整体关闭（加载器自身 shutdown 时调用）。 */
    fun releaseEverything(): List<ReleaseReport> {
        val ids = byPlugin.keys.toList()
        return ids.map { releaseAll(it) }
    }

    fun registeredKinds(pluginId: String): List<String> = byPlugin[pluginId]?.map { it.kind } ?: emptyList()

    fun totalRegistered(): Int = byPlugin.values.sumOf { it.size }
}

/** 一次回收的结果，供诊断与测试断言。 */
internal data class ReleaseReport(
    val pluginId: String,
    val closedKinds: List<String>,
    val failures: List<Pair<String, Throwable>>,
) {
    val hasFailures: Boolean get() = failures.isNotEmpty()
}

// ============================================================================
// ManagedExecutor 实现
// ============================================================================

/**
 * 受管执行器的实现。
 *
 * ⚠️ 【关键：不给 `raw`】。plugin-api 的 [ManagedExecutor] 之所以只有 submit /
 *    scheduleAtFixedRate，是因为一旦暴露底层 [ScheduledExecutorService]，
 *    插件就能 wrap 它、把它传给别的线程、或者 shutdown 掉别人的任务
 *    （同一执行器可能被复用于多个用途）。所以本类**持有** executor 但**不暴露**它。
 *
 * ⚠️ 【任务也要登记】：[submit] 返回的句柄本身是被核心登记的叶子资源。
 *    只登记 executor 而不登记任务是不够的——虽然 shutdownNow 会尝试终止在跑的线程，
 *    但一个已提交、尚未开始的任务在 shutdownNow 后会被丢弃而**不产生任何回调**，
 *    插件若在该任务的 finally 里写了清理逻辑就永远不会执行。
 *    显式取消并登记，才能让"该插件名下全部任务"成为可枚举的事实。
 */
internal class ManagedExecutorImpl(
    private val pluginId: String,
    private val name: String,
    private val table: ManagedResourceTable,
    threadNamePrefix: String,
) : ManagedExecutor {
    private val closedFlag = AtomicBoolean(false)

    /**
     * ⚠️ 线程工厂必须做两件事，否则卸载后线程会钉住 ClassLoader：
     *   1. **命名**：线程名带插件 id，泄漏时 `jstack` 一眼能看出是谁漏的
     *      （匿名 `pool-3-thread-1` 是排查成本最高的形态）。
     *   2. **daemon = true**：即使某个插件真的漏了线程，也不阻止 JVM 退出。
     *      这是兜底——正常的回收路径由 [closeManaged] 保证。
     */
    private val executor: ScheduledExecutorService =
        Executors.newScheduledThreadPool(
            1,
            ThreadFactory { r ->
                Thread(r, "$threadNamePrefix-$name").apply { isDaemon = true }
            },
        )

    override val resourceKind: String get() = ManagedExecutor.KIND

    override fun submit(task: Runnable): ManagedTask {
        checkNotClosed()
        return ManagedTaskImpl(runnable = task, executor = executor, table = table, pluginId = pluginId)
            .also { it.startNow() }
    }

    override fun scheduleAtFixedRate(
        initialDelay: Duration,
        period: Duration,
        task: Runnable,
    ): ManagedTask {
        checkNotClosed()
        return ManagedTaskImpl(runnable = task, executor = executor, table = table, pluginId = pluginId)
            .also { it.startPeriodic(initialDelay, period) }
    }

    private fun checkNotClosed() {
        check(!closedFlag.get()) {
            "受管执行器 $name（插件 $pluginId）已被核心回收，不得再提交任务。" +
                "这通常意味着插件在 onStop 之后仍尝试提交——" +
                "请检查 onStop 是否真的停止了工作循环。"
        }
    }

    override fun closeManaged() {
        if (!closedFlag.compareAndSet(false, true)) return
        // ⚠️ shutdownNow 而非 shutdown：卸载语义是"立刻停止"，不是"排空队列"。
        //    待执行任务由各自的 ManagedTaskImpl 单独取消（见 submit 的注释）。
        executor.shutdownNow()
        // 有界等待，避免某个不响应中断的插件任务把卸载流程卡死。
        // 超时不抛异常：回收已经发起（shutdownNow 已生效），
        // 卡住的是插件自己的线程，不该拖垮运维操作。
        runCatching { executor.awaitTermination(2, TimeUnit.SECONDS) }
    }
}

/**
 * 受管任务的实现。一个 [ManagedTask] 对应一次提交。
 *
 * ⚠️ 【任务同时被"插件的句柄"与"核心的登记表"引用】。
 *    插件调 [cancel] 与核心调 [closeManaged] 必须都幂等，且都必须真正取消 [future]。
 *    故两条路径都收敛到 [cancelFuture]。
 */
internal class ManagedTaskImpl(
    private val runnable: Runnable,
    private val executor: ScheduledExecutorService,
    private val table: ManagedResourceTable,
    private val pluginId: String,
) : ManagedTask {
    private val cancelled = AtomicBoolean(false)

    @Volatile
    private var future: Future<*>? = null

    /** ⚠️ submit 的包装里要吞掉 RejectedExecutionException 之外的异常吗？——不吞。
     *  插件任务自身抛异常应当被它自己的代码处理；加载器只保证"取消"与"登记"。 */
    fun startNow() {
        future = executor.submit(runnable)
        table.register(pluginId, ManagedTask.KIND, this, leaf = true)
    }

    fun startPeriodic(
        initialDelay: Duration,
        period: Duration,
    ) {
        future =
            executor.scheduleAtFixedRate(
                runnable,
                initialDelay.toMillis(),
                period.toMillis(),
                TimeUnit.MILLISECONDS,
            )
        table.register(pluginId, ManagedTask.KIND, this, leaf = true)
    }

    override val resourceKind: String get() = ManagedTask.KIND

    override fun cancel() = cancelFuture()

    override fun closeManaged() = cancelFuture()

    private fun cancelFuture() {
        if (!cancelled.compareAndSet(false, true)) return
        // mayInterruptIfRunning = true：周期任务若正卡在 IO 上，不中断就取消不掉。
        runCatching { future?.cancel(true) }
    }
}

// ============================================================================
// ManagedWatchService 实现
// ============================================================================

/**
 * 受管目录监听器的实现。
 *
 * ⚠️ 【为什么它必须登记在**插件**名下】：WatchService 内部持有守护线程，
 *    登记的 WatchKey 引用监听路径，而路径背后的闭包引用插件对象。
 *    插件卸载后若不关闭，线程继续跑并持有插件类 → ClassLoader 无法回收（§6.3）。
 *
 * ⚠️ 【不给 `raw`】：插件的入口只有 [register]；关闭由核心做。
 */
internal class ManagedWatchServiceImpl(
    private val pluginId: String,
    private val name: String,
    private val resources: ManagedResourceTable,
) : ManagedWatchService {
    private val closedFlag = AtomicBoolean(false)

    private val delegate: WatchService =
        java.nio.file.FileSystems
            .getDefault()
            .newWatchService()

    /** 本监听器注册出去的全部 watch，回收时要一并取消。 */
    private val watches = java.util.Collections.synchronizedList(ArrayList<ManagedWatchImpl>())

    override val resourceKind: String get() = ManagedWatchService.KIND

    override fun register(
        dir: Path,
        vararg kinds: WatchEvent.Kind<*>,
    ): ManagedWatch {
        check(!closedFlag.get()) {
            "受管 WatchService $name（插件 $pluginId）已被核心回收，不得再注册目录。"
        }
        // ⚠️ 注册入口在 **Path**（它实现 Watchable）上，方向是 `dir.register(watchService, kinds)`；
        //    WatchService 只有 poll/take。写成 `watchService.register(dir, ...)` 是
        //    NIO 里最常见的笔误之一，编译器会报 unresolved。
        val key: WatchKey = dir.register(delegate, *kinds)
        return ManagedWatchImpl(key, watches, resources, pluginId).also {
            watches.add(it)
            // ⚠️ 字段叫 `resources`（不是 `table`），写作 `resources.register(...)`：
            //    本类的成员方法也叫 register，字段与方法同名会让重载解析依赖参数个数
            //    等细节，可读性与稳健性都差。显式区分名字。
            resources.register(pluginId, ManagedWatch.KIND, it, leaf = true)
        }
    }

    override fun closeManaged() {
        if (!closedFlag.compareAndSet(false, true)) return
        // 先取消全部 watch（释放路径与其闭包引用），再关监听器本体。
        watches.toList().forEach { runCatching { it.closeManaged() } }
        watches.clear()
        runCatching { delegate.close() }
    }
}

/** 单个目录的监听句柄。 */
internal class ManagedWatchImpl(
    private val key: WatchKey,
    private val owner: MutableList<ManagedWatchImpl>,
    private val table: ManagedResourceTable,
    private val pluginId: String,
) : ManagedWatch {
    private val cancelled = AtomicBoolean(false)

    override val resourceKind: String get() = ManagedWatch.KIND

    override fun cancel() = closeManaged()

    override fun closeManaged() {
        if (!cancelled.compareAndSet(false, true)) return
        runCatching { key.cancel() }
        owner.remove(this)
    }
}
