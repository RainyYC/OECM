/*
 * OECM — plugin-loader 测试载体：跨 ClassLoader 观测通道
 *
 * ⚠️⚠️ 这个类【只在测试类路径上】，刻意【不】复制进假插件 jar。这是本文件存在的全部理由，
 *      不是随手放的。理由有两层，缺一层这个通道就失效：
 *
 *  1. 它必须被【父加载器】解析。§6.3 规定每插件一个独立 URLClassLoader 且 parent-first，
 *     所以插件里调用 `FakeRecorder.record(...)` 会一路委派到测试类路径上的这一份，
 *     于是【所有插件共用一个静态状态】。若把它也打进每个 jar，则每个插件各有一份，
 *     观测数据落在各自的 ClassLoader 里，测试侧看不到任何东西——而且不会报错，
 *     只会表现为"事件列表是空的"，是最难查的那种静默失效。
 *
 *  2. 它必须【只存不可变数据】（字符串），绝不持有任何插件对象。
 *     一旦这里留下 `Plugin` / `Class` / `ClassLoader` 引用，插件卸载后 URLClassLoader
 *     就永远不可回收——于是"卸载是否真的释放了类"这条测试会因为【测试载体自己】
 *     而永远失败，且失败原因指向被测代码，误导性极强。
 *     故本类只有 String / long 字段，注释里把这个约束钉死。
 *
 * ⚠️ 使用边界：这是【测试内】的观测工具，不是生产代码，不进入 src/main。
 *    插件实现者（含真实插件）不得依赖它——它只用来让测试看得见生命周期与泄漏。
 */
package com.oecm.plugin.loader.test

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * 假插件的生命周期与探针记录器。
 *
 * 线程安全：假插件可能被加载器的 WatchService 线程或测试线程调用，
 * 且 fake-resource-leaker 的周期任务在独立线程上写探针。故全部用并发容器。
 */
object FakeRecorder {
    /**
     * 全局单调序号。
     *
     * ⚠️ 存在的理由：跨插件的事件顺序不能靠"各自列表的索引"拼出来——
     *    拓扑排序要断言的恰恰是【A 的 onStart 早于 B 的 onStart】这类跨插件时序，
     *    而每个插件各有一份列表，索引之间没有可比性。一个全局自增序号才能恢复真实顺序。
     */
    private val sequence = AtomicLong(0)

    /** traceId → 事件列表（含全局序号）。 */
    private val events = ConcurrentHashMap<String, CopyOnWriteArrayList<TracedEvent>>()

    /** traceId → 探针键值（如 leaker 的 tick 计数、buildTag）。 */
    private val probes = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()

    /** 出现过的一切 traceId（按注册顺序）。 */
    private val knownIds = CopyOnWriteArrayList<String>()

    /**
     * 一个带全局序号的事件。
     *
     * 用 data class 但只含不可变字段——见类注释第 2 条约束。
     */
    data class TracedEvent(
        val seq: Long,
        val traceId: String,
        val name: String,
    )

    /** 插件类被加载时调用（构造器里）。幂等。 */
    @JvmStatic
    fun register(
        traceId: String,
        buildTag: String,
    ) {
        knownIds.addIfAbsent(traceId)
        // 记录 buildTag 而不是覆盖：reload 后新旧 jar 的 buildTag 会不同，
        // 测试据此区分"换了新 jar"与"旧 jar 重新加载了一遍"。
        probe(traceId, PROBE_BUILD_TAG, buildTag)
    }

    /** 记录一个生命周期事件。 */
    @JvmStatic
    fun record(
        traceId: String,
        event: String,
    ) {
        knownIds.addIfAbsent(traceId)
        events
            .computeIfAbsent(traceId) { CopyOnWriteArrayList() }
            .add(TracedEvent(sequence.incrementAndGet(), traceId, event))
    }

    /** 写一个观测探针（值一律是字符串）。 */
    @JvmStatic
    fun probe(
        traceId: String,
        key: String,
        value: String,
    ) {
        knownIds.addIfAbsent(traceId)
        probes.computeIfAbsent(traceId) { ConcurrentHashMap() }[key] = value
    }

    /** 读一个观测探针；无则为 null。 */
    @JvmStatic
    fun probeOrNull(
        traceId: String,
        key: String,
    ): String? = probes[traceId]?.get(key)

    /** 已登记的 traceId 全集。 */
    fun knownTraceIds(): List<String> = knownIds.toList()

    /** 某插件的生命周期事件名列表（按发生顺序）。 */
    @JvmStatic
    fun eventsOf(traceId: String): List<String> = events[traceId]?.map { it.name } ?: emptyList()

    /** 某插件的构建标记；未登记则为 null。 */
    @JvmStatic
    fun buildTagOf(traceId: String): String? = probeOrNull(traceId, PROBE_BUILD_TAG)

    /**
     * 全部插件的合并时间线（按全局发生顺序）。
     *
     * ⚠️ 这是拓扑排序断言的唯一正确数据源：不能对各插件的列表分别取索引再比较。
     *    返回值形如 `[("fake-chain-c","onStart"), ("fake-chain-b","onStart"), ...]`。
     */
    fun timeline(): List<Pair<String, String>> =
        events.values
            .flatten()
            .sortedBy { it.seq }
            .map { it.traceId to it.name }

    /** 某个 traceId 在全局时间线上的位置（首次出现的序号）；未出现则为 null。 */
    fun firstSeqOf(
        traceId: String,
        event: String,
    ): Long? = events[traceId]?.firstOrNull { it.name == event }?.seq

    /** 断言用：把时间线渲染成可读文本（失败消息里直接看得到顺序）。 */
    fun timelineAsString(): String = timeline().joinToString("\n") { "  #${it.first} -> ${it.second}" }

    /**
     * 清空全部状态。
     *
     * ⚠️ 必须在每个测试方法前调用。否则上一个用例的插件事件会混进来，
     *    而断言"事件序列恰好等于 X"就会因为多出来的前缀而随机失败——
     *    且失败方向取决于测试执行顺序，属于最难复现的一类。
     */
    fun reset() {
        events.clear()
        probes.clear()
        knownIds.clear()
        sequence.set(0)
    }

    /** 探针键：构建标记。 */
    const val PROBE_BUILD_TAG = "buildTag"

    /** 探针键：周期任务的心跳计数（fake-resource-leaker 用）。 */
    const val PROBE_TICKS = "ticks"
}
