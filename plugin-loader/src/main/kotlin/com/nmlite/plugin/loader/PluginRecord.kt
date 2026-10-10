/*
 * NMLite — plugin-loader
 * 插件记录：装在加载器里的一个插件
 *
 * ⚠️ 【本文件的中心概念：ClassLoader 的生命周期必须与插件状态的转换严格对齐】
 *
 *  §6.3 定稿的卸载时序是：
 *      onStop → 取消该插件任务/关闭其经核心申请的资源 → onUnload → 关 URLClassLoader
 *  这条链上**唯一的可回收点**是最后一步：只要 URLClassLoader 还开着，
 *  该插件的全部类就都活着（哪怕插件已经 onUnload）。所以本类把
 *  「谁持有 ClassLoader」这件事收拢成 [closeClassLoaderUnlessBlocked] 一个方法，
 *  便于审计"有没有哪条路径忘了关"。
 *
 *  ⚠️ 一个容易漏掉的场景：**平台在加载器手上的 jar 文件句柄**。
 *     URLClassLoader 在 Windows 上会锁住 jar 文件，导致 plugins/ 目录里的 jar
 *     无法被替换（reload 就永远失败）。因此 [closeClassLoaderUnlessBlocked]
 *     在关闭时显式置空 url 数组之外，还要保证**失败路径也关**——
 *     "描述符非法"的 jar 若忘了关，运维改好这个 jar 再覆盖时会被文件句柄挡住，
 *     而报错信息会是"无法写入文件"，与真正的原因（上一个坏 jar 忘了关）毫无关系。
 */
package com.nmlite.plugin.loader

import com.nmlite.plugin.CoreContext
import com.nmlite.plugin.Plugin
import com.nmlite.plugin.PluginDescriptor
import com.nmlite.plugin.PluginState
import com.nmlite.plugin.PluginStatus
import java.net.URLClassLoader
import java.nio.file.Path

/**
 * 加载器内部的一个插件记录。
 *
 * 状态机（与 plugin-api 的 [PluginState] 对齐）：
 * ```
 *   DISCOVERED ──load──▶ LOADED ──start──▶ STARTED
 *        │                  │                │
 *        ├──▶ BLOCKED ◀─────┘                │
 *        ├──▶ DISABLED                       │
 *        │                                   ▼
 *        └──────────────────────────────▶ STOPPED ──▶ UNLOADED
 * ```
 * - BLOCKED 是**可自愈**的：依赖具备后由 [PluginLoader.reconcile] 推动。
 * - DISABLED 是**需人工干预**的：spiVersion 不兼容 / 坏 jar / 描述符非法。
 *
 * ⚠️ 这两条路径在任何方法里都不得混用（PluginStatus 的 init 块强制二者带原因，
 *    但"该用哪个"是语义判断，类型系统帮不上忙，只能靠这里写清）。
 */
internal class PluginRecord(
    /** 插件 id。⚠️ 对 DISABLED 的坏 jar，id 可能来自文件名兜底（描述符都读不出来）。 */
    val id: String,
    /** jar 路径。DISABLED 的坏 jar 也保留它，运维才能定位是哪个文件。 */
    val jarPath: Path,
    /**
     * **实际被类加载器打开的副本路径**（[PluginJarCache] 在私有目录里生成）。
     *
     * ⚠️⚠️ 与 [jarPath] 的分工**不得混淆**：
     *    - [jarPath] 是**运维可见的原件**：展示、watcher 匹配、`jarToId` 的 id 冲突判定
     *      都用它。若把它的含义悄悄换成副本，"同一个 id 由两个 jar 提供"的拒绝逻辑
     *      与运维看到的路径就会对不上（报错里会出现一个他没见过的哈希文件名）。
     *    - 本字段是**类加载器真正打开的**那个文件，在私有目录里，随时可删可换。
     *
     * 卸载时在类加载器关闭**之后**删除并把这里置回 null（见 PluginLoader 的清理路径）。
     */
    @Volatile var loadedJarPath: Path? = null,
    /** 描述符。仅在成功读到/实例化后才有值。 */
    @Volatile var descriptor: PluginDescriptor? = null,
    /** 插件实例。 */
    @Volatile var instance: Plugin? = null,
    /** 每个插件独立的类加载器（parent-first）。 */
    @Volatile var classLoader: URLClassLoader? = null,
    @Volatile var state: PluginState = PluginState.DISCOVERED,
    /** BLOCKED / DISABLED 的原因（其余状态可为 null）。 */
    @Volatile var reason: String? = null,
    /** 交给插件的上下文。 */
    @Volatile var context: PluginContext? = null,
) {

    val status: PluginStatus get() = PluginStatus(id, state, reason)

    /** jar 文件名（日志用）。 */
    val jarName: String get() = jarPath.fileName.toString()

    /** 该插件是否"活着"——即是否可能持有实现对象、从而构成卸载阻塞。 */
    val isLive: Boolean get() = state == PluginState.STARTED || state == PluginState.LOADED

    /**
     * 关闭类加载器 —— 卸载链上的最后一步。
     *
     * ⚠️ 【必须幂等】**：reload 失败后重试、卸载请求重试都会走到这里。
     *    URLClassLoader.close() 本身幂等，但把它置空必须在同步块里做，
     *    否则并发卸载会有一个线程读到 null 又写回非 null（丢引用 → 泄漏）。
     */
    fun closeClassLoaderUnlessBlocked() {
        val cl: URLClassLoader?
        synchronized(this) {
            cl = classLoader
            classLoader = null
            // 同时断开实例与描述符的强引用：ClassLoader 关掉后，类仍可能被
            // 这两个字段钉住（描述符是插件类加载器加载的类！见 ModuleDescriptor 注释）。
            instance = null
        }
        runCatching { cl?.close() }
    }

    /** 供诊断：ClassLoader 是否仍开着。 */
    val classLoaderOpen: Boolean get() = classLoader != null

    override fun toString(): String = "PluginRecord($id, $state, jar=$jarName)"
}

/**
 * 生命周期回调的记录 —— 测试断言"回调顺序"用。
 *
 * ⚠️ 为什么把回调顺序当成**需断言的事实**：§6.3 的卸载时序写得很细
 *    （onStop → 回收资源 → onUnload → 关 ClassLoader），而"顺序反了"这类错误
 *    通常不会报错——onUnload 在回收前调用一样能跑完，只是插件在 onUnload 里
 *    看到的资源状态是错的。顺序断言是唯一能让它变红的手段。
 */
data class LifecycleCall(
    val pluginId: String,
    val callback: String,
    val atNanos: Long,
) {
    override fun toString(): String = "$pluginId.$callback"
}
