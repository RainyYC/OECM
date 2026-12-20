/*
 * OECM — plugin-loader
 * 插件目录监听（§6.3「WatchService 监听 plugins/ 增/删/改 → load/unload/reload」）
 *
 * ⚠️⚠️ 【本类的 WatchService 是**核心自己的**，不走受管工厂】
 *
 *  §6.3 的"受管资源工厂"是给**插件**用的：插件想监听别的目录时，
 *  必须经 `CoreContext.newWatchService(...)` 申请，这样 onStop 时核心才能回收。
 *  （见 plugin-api 的 ManagedWatchService 注释，以及 Lead 在补契约时的提醒。）
 *
 *  而本类监听的是 plugins/ —— 它是**加载器自身**的基础设施，与插件生命周期无关，
 *  也不属于任何插件。所以这里直接用 `FileSystems.getDefault().newWatchService()`。
 *
 *  ⚠️ 这两件事很容易混为一谈，而混了的后果很具体：
 *     若加载器把自己的监听器"登记"到某个插件名下，那个插件卸载时监听器就被关了，
 *     热插拔当场失效——而症状是"插件卸载后再也不响应新增 jar"，
 *     既没有报错也不在插件状态里，排查起来毫无线索。
 *
 * ⚠️⚠️ 【事件处理必须"去抖 + 幂等"，否则会自我伤害】
 *   WatchService 对一次文件写入通常会投递**多个**事件（CREATE 后紧跟 MODIFY，
 *   覆盖文件时可能是 MODIFY×N）。若每个事件都直接触发装载，就会：
 *     - 反复实例化同一个插件（每次留下一个新 ClassLoader 与一份线程）
 *     - 在文件尚未写完时读到半截 jar → 报"jar 损坏"→ 把好插件标成 DISABLED
 *
 *   两条对策，都在本类里：
 *     1. **[去抖]** 事件先入队列，由工作线程按固定间隔批量处理（默认 150ms）。
 *        这也顺带合并了同一批次的多个事件。
 *     2. **[装载幂等]** 真正的"已装载就别再装"由 PluginLoader.install 保证
 *        （见它的注释）。本类不重复实现该逻辑——两处实现迟早分叉。
 *
 *   ⚠️ 还有第三条，容易被忽略：**文件可能还没写完**。去抖缓解但不能消除
 *      （大 jar 的拷贝可能超过去抖窗口）。因此本类对"装载失败"采取
 *      **不立刻定论**的策略：jar 消失或装载失败时只记录，不把插件永久标记为坏的；
 *      下一次事件（或 reconcile）会重试。理由：把一个正在拷贝中的 jar 判成
 *      "坏 jar → DISABLED"，运维看到的是一个**假故障**，而真相是它自己在写文件。
 */
package com.oecm.plugin.loader

import java.io.IOException
import java.nio.file.ClosedWatchServiceException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 监听插件目录的增删改并驱动加载器。
 *
 * @param loader 被驱动的加载器。
 * @param debounceMillis 去抖窗口（毫秒）。测试里可以调小。
 */
class PluginsDirectoryWatcher(
    private val loader: PluginLoader,
    private val debounceMillis: Long = 150,
) {
    private val dir: Path = loader.pluginsDir

    /**
     * ⚠️ 这个 WatchService **不**登记到任何插件名下，理由见文件头。
     */
    private val watchService: WatchService = FileSystems.getDefault().newWatchService()

    private val running = AtomicBoolean(false)

    /** 待处理路径队列（去抖用）。用 Set 语义避免同一路径堆叠。 */
    private val pending: MutableSet<Path> = ConcurrentHashMap.newKeySet()

    /** 通知工作线程"有活干"。 */
    private val wakeup = LinkedBlockingQueue<Unit>(1)

    private var thread: Thread? = null

    /** 观测到的操作（**只用于测试断言**，生产上等于一份审计线索）。 */
    private val observed = java.util.Collections.synchronizedList(ArrayList<WatcherAction>())

    /** 供测试等待"某一批事件处理完"。 */
    @Volatile
    private var processedLatch = CountDownLatch(0)

    /**
     * 开始监听。
     *
     * ⚠️ 目录不存在时**创建它**，而不是报错：首次部署时 plugins/ 往往还不存在，
     *    报错会让服务起不来，而这不是配置错误。
     */
    fun start() {
        if (!running.compareAndSet(false, true)) return
        Files.createDirectories(dir)
        register()
        thread =
            Thread({ runLoop() }, "oecm-plugin-watcher").apply {
                isDaemon = true
                start()
            }
    }

    private fun register() {
        dir.register(
            watchService,
            StandardWatchEventKinds.ENTRY_CREATE,
            StandardWatchEventKinds.ENTRY_DELETE,
            StandardWatchEventKinds.ENTRY_MODIFY,
        )
    }

    private fun runLoop() {
        while (running.get()) {
            try {
                // ⚠️ poll 而不是 take：take 会阻塞到有事件为止，于是"关闭"只能靠
                //    interrupt 打断——而 interrupt 在 poll/take 上的行为在不同
                //    事件类型下并不一致（某些平台返回 null 而不抛）。用 poll +
                //    超时 + running 标志，关闭路径是确定的。
                val key = watchService.poll(debounceMillis, TimeUnit.MILLISECONDS)
                if (key != null) {
                    drainEvents(key)
                    // 去抖：再等一个窗口，把紧随其后的事件一并收进来。
                    Thread.sleep(debounceMillis)
                    drainPendingInto(key)
                }
                // 无论是否有事件，都尝试处理已积累的待办。
                processPending()
            } catch (_: ClosedWatchServiceException) {
                return // 正常关闭
            } catch (_: InterruptedException) {
                return
            } catch (e: IOException) {
                // 目录被临时移走等：记录后继续，不终止监听线程。
                // ⚠️ 终止监听线程的症状是"热插拔静默失效"，比报错难查得多。
                observed.add(WatcherAction(null, ActionKind.ERROR, e.message ?: "IOException"))
            }
        }
    }

    private fun drainEvents(key: WatchKey) {
        key.pollEvents().forEach { event ->
            val name = event.context() as? Path ?: return@forEach
            val full = dir.resolve(name)
            if (!name.toString().endsWith(".jar")) return@forEach
            pending.add(full)
        }
        key.reset()
    }

    /** 把 key 上剩余的事件也收进来（去抖窗口内的后续事件）。 */
    private fun drainPendingInto(key: WatchKey) {
        drainEvents(key)
    }

    /**
     * 处理积累的待办路径。
     *
     * ⚠️ 每个路径的最终判据是**文件此刻是否存在**，而不是事件类型。
     *    理由：CREATE + DELETE 可能在同一个去抖窗口内到达（运维快速覆盖文件），
     *    按事件类型顺序处理会先装载再卸载，产生一次无意义的装卸。
     *    按"当前事实"处理则直接得到正确结果。
     */
    private fun processPending() {
        val snapshot = pending.toList()
        if (snapshot.isEmpty()) return
        val latch = CountDownLatch(snapshot.size)
        processedLatch = latch
        snapshot.forEach { path ->
            pending.remove(path)
            try {
                if (Files.isRegularFile(path)) {
                    handlePresent(path, latch)
                } else {
                    handleAbsent(path, latch)
                }
            } catch (e: Exception) {
                observed.add(WatcherAction(path, ActionKind.ERROR, "${e.javaClass.simpleName}: ${e.message}"))
                latch.countDown()
            }
        }
        // 不在这里 await：处理本身是同步的，latch 只供测试用。
    }

    private fun handlePresent(
        path: Path,
        latch: CountDownLatch,
    ) {
        try {
            val known = knownIdOf(path)
            if (known == null) {
                val outcome = loader.install(path)
                observed.add(WatcherAction(path, ActionKind.INSTALL, outcome.status.reason))
            } else {
                // ⚠️ 已装载的路径再次收到事件 = 文件被替换（就地升级）。
                //    **必须走 reload**（它带完整依赖校验），不能直接 install：
                //    install 是幂等空操作，会让"覆盖 jar"静默无效——
                //    运维以为升级生效了，实际跑的还是旧代码。
                val outcome = loader.reload(known, path)
                observed.add(WatcherAction(path, ActionKind.RELOAD, outcome.status.reason))
            }
            // 装载/重载之后调和：可能解锁了此前 BLOCKED 的消费方。
            loader.reconcile()
        } catch (e: Exception) {
            observed.add(WatcherAction(path, ActionKind.ERROR, "${e.javaClass.simpleName}: ${e.message}"))
        } finally {
            latch.countDown()
        }
    }

    private fun handleAbsent(
        path: Path,
        latch: CountDownLatch,
    ) {
        try {
            val id = knownIdOf(path)
            if (id != null) {
                // ⚠️ 文件被删除 → 卸载。这里**可能返回 BLOCKED**（还有活的依赖方），
                //    而这是正确行为：运维删掉一个正被依赖的 jar，系统不会为了
                //    "让文件删除生效"而抽掉依赖方脚下的实现。
                //    结果被记进 observed，宿主可据此告警（"有人删了正被依赖的插件"）。
                val outcome = loader.unload(id)
                observed.add(WatcherAction(path, ActionKind.UNLOAD, outcome.status.reason))
            }
        } catch (e: Exception) {
            observed.add(WatcherAction(path, ActionKind.ERROR, "${e.javaClass.simpleName}: ${e.message}"))
        } finally {
            latch.countDown()
        }
    }

    /** 该路径当前对应哪个已装载插件（没有则 null）。 */
    private fun knownIdOf(path: Path): String? = loader.loadedIds().firstOrNull { loader.jarOf(it) == path }

    /** 停止监听（不卸载插件）。 */
    fun close() {
        if (!running.compareAndSet(true, false)) return
        runCatching { watchService.close() }
        thread?.interrupt()
        thread?.join(2000)
        thread = null
    }

    /** 观测到的操作（测试断言用）。 */
    fun observedActions(): List<WatcherAction> = observed.toList()

    /**
     * 测试辅助：阻塞等待"待办队列被清空"。
     *
     * ⚠️ 带超时且**返回是否清空**，而不是无脑等待。测试若在超时后仍继续，
     *    它断言的会是"还没处理"的中途状态——那才是最坏的结果：
     *    测试偶发失败，且失败原因看起来像被测代码的 bug。
     */
    fun awaitQuiescence(timeoutMillis: Long = 5000): Boolean {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        while (System.nanoTime() < deadline) {
            if (pending.isEmpty()) {
                // 队列空，再给一个去抖窗口让可能的新事件落地。
                Thread.sleep(debounceMillis + 20)
                if (pending.isEmpty()) return true
            } else {
                Thread.sleep(10)
            }
        }
        return false
    }
}

/** 监听器观测到的一次操作。 */
data class WatcherAction(
    val path: Path?,
    val kind: ActionKind,
    val detail: String?,
)

enum class ActionKind { INSTALL, RELOAD, UNLOAD, ERROR }
