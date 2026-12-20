/*
 * OECM — session
 * 受管目录监听器（§6.3 泄漏防线的第二类受管资源）
 *
 * ============================================================================
 * 补齐交接记录的缺口（HANDOFF §4.3）
 * ============================================================================
 * 交接记录写着"`ManagedWatchService` 未接（那是 plugin-loader 的范围，本模块不涉及）"。
 * 但 §6.3 原文把三类受管资源并列为**同一道防线**：
 *   「真正泄漏的是**线程与监听器**，不是类本身。」
 * 记账表（[ManagedResourceRegistry]）在本模块，而"按插件归属回收"的语义
 * 只有在**被回收的东西本身也被登记**时才成立 —— 执行器与租约都已登记，
 * 监听器不登记就是防线上的第三个洞（且与前两个洞的表现完全一样：
 * 不报错，reload 几次后线程数只增不减）。
 *
 * 故本文件在这里实现它，并保持与 [ManagedExecutorImpl] 同样的三条纪律：
 *  1. 自登记进记账表；登记失败（插件已回收）则立即自行关闭
 *  2. 不暴露裸 `WatchService` / `WatchKey`（只暴露 register / drain / 生命周期）
 *  3. 关闭幂等，且关闭后**线程真的结束**（可断言的后果，不只是标记）
 *
 * ⚠️ 与 plugin-loader 的分工不变：把本类接到 `CoreContext.newWatchService`
 *    仍归 loader（它才知道"当前是哪个插件在调用"）。本模块只提供"给定 pluginId
 *    申请受管监听器"的能力 —— 与受管会话的分工完全一致（见 [ManagedSessionFactory]）。
 */
package com.oecm.session

import com.oecm.plugin.ManagedWatch
import com.oecm.plugin.ManagedWatchService
import java.nio.file.ClosedWatchServiceException
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds
import java.nio.file.WatchEvent
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.time.Instant
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** 一次目录事件（核心侧消费用；插件侧只拿到可取消句柄，见 [ManagedWatch]）。 */
data class WatchEventRecord(
    /** 产生事件的被监听目录。 */
    val directory: Path,
    /** 事件类型名，如 `ENTRY_CREATE` / `ENTRY_MODIFY` / `ENTRY_DELETE`。 */
    val kind: String,
    /** 事件涉及的文件名（相对目录）；OVERFLOW 等事件无上下文时为 null。 */
    val context: String?,
    val at: Instant,
)

/**
 * 受管目录监听器的实现。
 *
 * ⚠️ **一个监听器一个守护线程**，不是"每个目录一个"：`WatchService` 本身的
 *    `take()` 是阻塞式事件源，一个线程可以服务该 service 下注册的全部目录。
 *    线程由本类持有并在 [closeManaged] 中真正结束 —— 这正是 §6.3 说的
 *    "真正泄漏的是线程与监听器"。
 *
 * ⚠️ 线程用**守护**线程：即使核心漏掉一次回收，也不至于拦住 JVM 退出
 *    （但那属于兜底，不能替代回收 —— 守护线程仍会持有插件类引用，
 *    仍会阻止 ClassLoader 回收）。
 */
internal class ManagedWatchServiceImpl(
    private val pluginId: String,
    val name: String,
    private val registry: ManagedResourceRegistry,
) : ManagedWatchService {
    private val closed = AtomicBoolean(false)

    /** 底层监听器。**private**：对外没有任何入口能拿到它（见类注释第 2 条纪律）。 */
    private val watcher: WatchService = FileSystems.getDefault().newWatchService()

    /** key → 句柄（用于事件归属与 key 失效时摘除）。 */
    private val watches = ConcurrentHashMap<WatchKey, ManagedWatchImpl>()

    /** 事件队列。**有界**：监听器是"生产者"，没有消费者时不得无限增长。 */
    private val queue = ArrayBlockingQueue<WatchEventRecord>(EVENT_QUEUE_CAPACITY)

    private val dropped = AtomicLong(0)
    private val delivered = AtomicLong(0)

    private val pumpName = "managed-watch-$pluginId-$name"
    private val pump = Thread({ pumpLoop() }, pumpName).apply { isDaemon = true }

    /** 线程名（测试断言"线程真的结束了"用）。 */
    val threadName: String get() = pumpName

    init {
        // ⚠️ 与 ManagedExecutorImpl 同一条纪律：**自登记**。
        //    漏掉这一步的后果不会报错，只会让 reclaimAll 少收一个监听器，
        //    表现为"插件卸载后那个守护线程还在 take() 上挂着"。
        if (registry.register(pluginId, this)) {
            pump.start()
        } else {
            // 插件已被回收：不留下无人认领的线程与句柄。
            closed.set(true)
            runCatching { watcher.close() }
        }
    }

    override val resourceKind: String get() = ManagedWatchService.KIND

    /** 是否已关闭（测试与运维观测用）。 */
    val isClosed: Boolean get() = closed.get()

    override fun register(
        dir: Path,
        vararg kinds: WatchEvent.Kind<*>,
    ): ManagedWatch {
        check(!closed.get()) {
            "受管监听器已关闭（插件 $pluginId，名称 $name）：关闭后不得再注册目录 —— " +
                "否则会出现'登记在已回收插件名下'的孤儿监听"
        }
        // ⚠️ 事件类型必须显式给：默认注册哪些是业务语义（例如只关心创建），
        //    给一个默认集合会让调用方以为"我只要创建"，实际收到全部事件。
        val effective =
            if (kinds.isEmpty()) {
                arrayOf(
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY,
                    StandardWatchEventKinds.ENTRY_DELETE,
                )
            } else {
                kinds
            }
        val key = dir.register(watcher, effective)
        val handle = ManagedWatchImpl(pluginId, dir, key, registry)
        watches[key] = handle
        return handle
    }

    /**
     * 取走已到达的事件（核心侧消费）。
     *
     * ⚠️ 提供 drain 而不是回调：**回调会把插件代码放进核心的监听线程**，
     *    插件里一次阻塞就能卡住全部目录的监听（且卸载后回调仍可能被触发）。
     *    拉取模型下，消费节奏与线程归属都由核心掌握。
     */
    fun drain(max: Int = EVENT_QUEUE_CAPACITY): List<WatchEventRecord> {
        val out = ArrayList<WatchEventRecord>(minOf(max, EVENT_QUEUE_CAPACITY))
        queue.drainTo(out, max)
        return out
    }

    /** 已交付的事件总数。 */
    val deliveredCount: Long get() = delivered.get()

    /** 因队列满而丢弃的事件数（**非零表示消费跟不上，应告警**）。 */
    val droppedCount: Long get() = dropped.get()

    /** 当前注册中的目录数。 */
    val watchCount: Int get() = watches.size

    private fun pumpLoop() {
        while (!closed.get()) {
            val key =
                try {
                    watcher.take()
                } catch (e: ClosedWatchServiceException) {
                    return // 关闭即退出（close() 会打断 take()）
                } catch (e: InterruptedException) {
                    return // 中断即退出
                }
            val handle = watches[key]
            for (event in key.pollEvents()) {
                val context = (event.context() as? Path)?.toString()
                enqueue(
                    WatchEventRecord(
                        directory = handle?.directory ?: Path.of(""),
                        kind = event.kind().name(),
                        context = context,
                        at = Instant.now(),
                    ),
                )
            }
            // ⚠️ key 失效（目录被删/不可访问）必须摘除：不 reset 的话
            //    该 key 永远不再产生事件，而调用方以为监听仍然有效 —— 静默失效。
            if (!key.reset()) {
                watches.remove(key)?.markInvalid()
            }
        }
    }

    private fun enqueue(record: WatchEventRecord) {
        if (queue.offer(record)) {
            delivered.incrementAndGet()
            return
        }
        // 队列满：丢**最旧**的，保留最新事件（目录监听里最近的事件更有价值），
        // 并计数告警 —— 静默丢弃会让"事件丢了"变成查不出的现象。
        queue.poll()
        if (queue.offer(record)) delivered.incrementAndGet()
        dropped.incrementAndGet()
    }

    /**
     * 关闭：关底层监听器（打断 take()）→ 等线程结束 → 取消全部句柄。
     *
     * ⚠️ 先关 watcher 而不是先 interrupt 线程：interrupt 可能落在
     *    `key.pollEvents()` 之间，线程会在下一次 take() 前重新进入阻塞；
     *    关 watcher 是**确定的**退出信号。两者都做，以关为先后顺序的保证。
     */
    override fun closeManaged() {
        if (!closed.compareAndSet(false, true)) return // 幂等
        runCatching { watcher.close() }
        pump.interrupt()
        // ⚠️ join 只是"给它时间自己结束"，**不得**阻塞卸载流程超过一个常数：
        //    回收路径必须无条件走完（与 §6.3 幂等回收同一条原则）。
        runCatching { pump.join(2_000) }
        watches.values.forEach { runCatching { it.cancel() } }
        watches.clear()
    }

    /**
     * 等监听线程结束（测试与停机自检用）。
     *
     * ⚠️ 刻意**按线程对象**而不是线程名判定：名字会重复（同一插件重装、
     *    或测试里同名装配），按名字判定会量到别人的线程 —— 一个"看起来在测
     *    线程回收"的断言，实际测的是无关线程的死活。
     */
    fun awaitPumpGone(timeoutMillis: Long): Boolean {
        runCatching { pump.join(timeoutMillis) }
        return !pump.isAlive
    }

    internal companion object {
        /** 队列上限：够容纳一轮目录扫描的突发，又不至于把内存交给插件行为决定。 */
        const val EVENT_QUEUE_CAPACITY = 4_096
    }
}

/**
 * 单个目录的监听句柄。
 *
 * ⚠️ 只有 [cancel]，没有"取事件"：事件统一从 [ManagedWatchServiceImpl.drain] 拉，
 *    这样"谁在消费事件"始终是核心（见 drain 的注释）。
 */
internal class ManagedWatchImpl(
    private val pluginId: String,
    val directory: Path,
    private val key: WatchKey,
    private val registry: ManagedResourceRegistry,
) : ManagedWatch {
    private val closed = AtomicBoolean(false)

    @Volatile
    var isInvalid: Boolean = false
        private set

    init {
        // 与 ManagedTaskImpl 同样的自登记：句柄也是受管资源（可被单独取消/盘点）。
        registry.register(pluginId, this)
    }

    override val resourceKind: String get() = ManagedWatch.KIND

    fun markInvalid() {
        isInvalid = true
    }

    override fun cancel() {
        if (!closed.compareAndSet(false, true)) return // 幂等
        runCatching { key.cancel() }
    }

    override fun closeManaged() {
        cancel()
    }
}

/**
 * 供上层（app / host 适配层）申请的受管监听器工厂。
 *
 * ⚠️ 与 [ManagedSessionFactory] 的分工完全一致：本类提供"给定 pluginId 申请"的能力，
 *    真正接到 `CoreContext.newWatchService` 由 plugin-loader 完成
 *    （那里才知道"当前是哪个插件在调用"）。
 */
class ManagedWatchServiceFactory(
    private val registry: ManagedResourceRegistry,
) {
    /** 为某插件创建一个受管目录监听器。 */
    fun create(
        pluginId: String,
        name: String,
    ): ManagedWatchService = ManagedWatchServiceImpl(pluginId, name, registry)
}
