/*
 * NMLite — plugin-api
 * 插件生命周期与宿主上下文（CoreContext）
 *
 * ⚠️ 本文件承载 §6.3 的两条硬约束，它们都不是风格问题：
 *
 *  1. 【卸载时序】onStop → 取消该插件任务/关闭其经核心申请的资源 → onUnload → 关 URLClassLoader。
 *  2. 【泄漏防线在 API 层面】CoreContext 只暴露【受管资源工厂】，插件拿不到裸
 *     Executors / 裸连接；onStop 时核心强制回收该插件名下全部受管资源。
 *
 * 为什么第 2 条要写进类型而不是文档：§6.3 的原话是「真正泄漏的是**线程与监听器**，
 * 不是类本身」。一个插件作者完全可能出于好意写下 `Executors.newFixedThreadPool(...)`
 * —— 编译通过、运行正常、卸载后线程仍在跑，且它持有插件类的引用，
 * 于是 URLClassLoader 也无法回收。这类错误【不会报错】，只会让每次 reload 泄漏一批线程。
 *
 * 所以正确的防线是：**让插件在类型层面拿不到裸 Executor**。
 * 它能拿到的只有 [ManagedExecutors] 这类工厂，而工厂登记的资源在 onStop 时被核心强制关闭。
 */
package com.nmlite.plugin

import java.time.Duration
import java.util.concurrent.ExecutorService
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 插件生命周期状态。
 *
 * ⚠️ 状态语义必须区分清楚，否则运维会误判：
 *
 * - [BLOCKED]：**依赖不满足**（requires 的能力无人提供，或提供方版本不匹配）。
 *   这是"等条件具备后可能自愈"的状态，不是错误。
 * - [DISABLED]：**不兼容或损坏**（spiVersion 不兼容 / jar 坏 / 描述符非法）。
 *   这是"需要人工干预"的状态。复用于 §6.3 的"坏 jar 不拖垮核心"。
 *
 * 把二者混成一个 "ERROR" 会让运维分不清"该等"还是"该修"。
 */
enum class PluginState {
    /** 已发现但尚未加载。 */
    DISCOVERED,

    /** 已实例化、onLoad 已调用，尚未 onStart。 */
    LOADED,

    /** 运行中。 */
    STARTED,

    /** 依赖不满足 —— 冻结，待依赖具备后可重新评估。 */
    BLOCKED,

    /** 不兼容或损坏 —— 需人工干预。附 [PluginStatus.reason]。 */
    DISABLED,

    /** onStop 已调用，等待 onUnload / 关闭 ClassLoader。 */
    STOPPED,

    /** 完全卸载。 */
    UNLOADED,
}

/** 插件当前状态 + 人可读原因（BLOCKED / DISABLED 必须带原因）。 */
data class PluginStatus(
    val id: String,
    val state: PluginState,
    val reason: String? = null,
) {
    init {
        // ⚠️ BLOCKED / DISABLED 必须带原因：这两种状态运维一定要知道"为什么"，
        //    而"启动失败但日志里只有一行 FAILED"是排查成本最高的形态。
        require(state != PluginState.BLOCKED || reason != null) {
            "BLOCKED 状态必须附原因（缺少哪个能力/哪个版本），插件=$id"
        }
        require(state != PluginState.DISABLED || reason != null) {
            "DISABLED 状态必须附原因（spiVersion 不兼容 / jar 损坏），插件=$id"
        }
    }
}

/**
 * 受管资源的句柄基类。
 *
 * ⚠️ 插件通过 [CoreContext] 申请的一切资源都实现本接口。核心在 onStop 时
 *    遍历该插件名下全部句柄并强制 [closeManaged]。
 *
 *    这不是"建议插件的 onStop 里记得关"——是核心【强制】回收，
 *    因为依赖插件自觉就一定会漏（§6.3）。
 */
interface ManagedResource : AutoCloseable {
    /** 资源类型名，用于日志与泄漏报告（如 "executor" / "watch-service"）。 */
    val resourceKind: String

    /** 核心调用；实现必须是幂等的（重复调用不得抛异常）。 */
    fun closeManaged()

    override fun close() = closeManaged()
}

/**
 * 受管执行器包装。
 *
 * ⚠️ 【关键设计：只暴露提交能力，不暴露 ExecutorService 本身】
 *    如果这里 `val raw: ExecutorService`，插件就能拿到它去做
 *    `shutdownNow` 之外的事（比如 wrap 再传给别的线程），泄漏防线就破了。
 *    故这里只给 [submit] / [scheduleAtFixedRate] 这类【提交入口】，
 *    生命周期完全由核心掌握。
 */
interface ManagedExecutor : ManagedResource {

    /** 提交一个任务。返回可取消句柄。 */
    fun submit(task: Runnable): ManagedTask

    /** 固定间隔周期任务。 */
    fun scheduleAtFixedRate(initialDelay: Duration, period: Duration, task: Runnable): ManagedTask

    companion object {
        const val KIND = "executor"
    }
}

/** 可取消任务句柄。核心在 onStop 时会取消该插件名下全部任务。 */
interface ManagedTask : ManagedResource {
    fun cancel()

    companion object {
        const val KIND = "task"
    }
}

/**
 * 受管目录监听器（§6.3 明确要求的第二类受管资源）。
 *
 * ⚠️ 【为什么 WatchService 必须受管 —— 它是"监听器型泄漏"的典型】
 *    §6.3 原话："真正泄漏的是**线程与监听器**，不是类本身。"
 *    `WatchService` 内部持有一个守护线程，且注册的 `WatchKey` 会引用监听路径。
 *    插件若自行 `FileSystems.getDefault().newWatchService()`：
 *      - 卸载后线程仍在跑（无法被核心取消）
 *      - 该线程持有插件的 `Watchable` 与闭包 → **ClassLoader 也无法回收**
 *    结果是每次 reload 泄漏一个线程，且症状要到运行数天后才显现。
 *
 * ⚠️ 【刻意不暴露裸 WatchService】：不给 `val raw: WatchService`，
 *    只给"注册"与"取事件"两个入口。理由同 [ManagedExecutor]。
 */
interface ManagedWatchService : ManagedResource {

    /**
     * 注册一个目录，返回可取消的监听句柄。
     *
     * @param kinds 感兴趣的事件类型（创建/修改/删除）。
     */
    fun register(dir: java.nio.file.Path, vararg kinds: java.nio.file.WatchEvent.Kind<*>): ManagedWatch

    companion object {
        const val KIND = "watch-service"
    }
}

/** 单个目录的监听句柄。取消后该目录不再产生事件。 */
interface ManagedWatch : ManagedResource {
    fun cancel()

    companion object {
        const val KIND = "watch"
    }
}

/**
 * 受管设备会话（§6.3 明确要求的第三类受管资源）。
 *
 * ⚠️ 【这是"插件结构上不得持有连接"在类型上的体现】
 *    本接口只暴露 [rpc] / [sessionId] / [device]，**不暴露任何底层连接对象**
 *    （没有 Socket、没有 SSH Channel、没有 Candidate 句柄）。
 *    插件能做的只有"通过核心收发 RPC"，会话的建立、复用、串行化、
 *    以及写路径的 candidate/confirmed-commit 全部由核心的 session 模块掌握。
 *
 * ⚠️ [sessionId] 是 §9.1 审计 "who" 的组成部分（who = 发起方 + 会话 id + message-id），
 *    故必须可读 —— 但它只用于标识，不含凭据。
 *
 * ⚠️ 再次强调边界（见 [CoreContext] 的说明）：本接口是"不递刀"，不是安全边界。
 *    同进程代码无法被阻止访问内存；真正的防线在进程外（§9.2/§9.7/§9.8）。
 */
interface ManagedSession : ManagedResource {

    /** 本会话对应的设备（不透明引用）。 */
    val device: com.nmlite.southbound.model.DeviceRef

    /** 会话标识，供审计记录 who 用。**不含凭据**。 */
    val sessionId: String

    /**
     * 经本会话收发一次 RPC。
     *
     * ⚠️ 单设备串行由核心保证（§6.4：并发操作同一 OXC 会触发 21001899）。
     *    调用方无需自行加锁 —— 但也不应假定"立即返回"，
     *    同一设备的多个请求会在核心侧排队。
     *
     * ⚠️ 写操作**不得**经此接口直接下发：写路径必须走核心的写记账通道
     *    （§9.1 要求插件无法绕过的写审计；§9.5 要求 candidate + confirmed-commit）。
     *    本方法用于**读**与"经核心编排的写"。
     */
    suspend fun rpc(request: Rpc): Reply

    companion object {
        const val KIND = "session"
    }
}

/**
 * 插件配置视图。
 *
 * ⚠️ 每个插件有【独立命名空间】（§6.3），插件 A 读不到插件 B 的配置。
 *    用接口而非 Map 暴露，是为了将来能加上"配置变更通知"而不破坏签名。
 */
interface PluginConfig {
    fun get(key: String): String?
    fun getOrDefault(key: String, default: String): String
    fun keys(): Set<String>
}

/**
 * 宿主上下文 —— 插件与核心之间的唯一接口（§6.3）。
 *
 * ⚠️ 【这个接口刻意很窄】。它不提供：
 *   - 裸 ExecutorService / ScheduledExecutorService（只有 [newExecutor]）
 *   - 裸 WatchService（只有 [newWatchService]）
 *   - 任何设备连接对象或凭据（设备访问一律经由 [DeviceRef] + [acquireSession]，
 *     且拿到的 [ManagedSession] 不含底层连接）
 *   - 对其它插件的直接引用（只经由 [capabilities] 查能力）
 *
 * ⚠️ 【三类受管资源（§6.3）必须齐全，缺一类就有一条泄漏路径】
 *   文档原文要求 CoreContext 暴露"受管 executor、受管 WatchService、受管会话"。
 *   初版实现只做了 executor —— 后两类是 Lead 复核 §6.3 时补上的。
 *   为什么不能少：**真正泄漏的是线程与监听器，不是类本身**。
 *   WatchService 与 Session 各自持有线程/连接，插件若自行创建，
 *   卸载后既无法被核心回收，又会通过引用阻止 ClassLoader 回收类。
 *
 * ⚠️⚠️ 【但必须说清：这条窄接口是"不主动递刀"，不是"安全边界"】
 *
 *    §6.2 原文写"插件【结构上】不得持有连接与凭据"。该措辞把一条**设计约束**
 *    说成了**安全保证**，而后者在同进程模型下做不到：
 *
 *      - 同一 JVM 内无法阻止一段代码访问另一个对象。这不是工程问题，是模型问题。
 *      - `SecurityManager` 自 Java 17 弃用、18 起**默认禁用**（本机 JDK 21 实测
 *        调用 `System.setSecurityManager` 直接抛 `UnsupportedOperationException`）。
 *      - 独立 `ClassLoader` 是**生命周期**机制，不是安全边界——同进程代码可反射
 *        `setAccessible(true)` 绕过可见性。
 *      - 内存加密的密钥也在同一进程里。
 *
 *    所以本接口的准确定位是：**API 层不提供凭据类型与连接入口，使插件无法"顺手"
 *    持有它们**（多数泄漏正是顺手造成的：把传入的凭据存成字段、写进日志、
 *    或被闭包捕获）。这一条**可验证**（见 `SpiContractTest` 的结构断言）。
 *
 *    真正防恶意的边界在**进程之外**，见 §9，且不能省：
 *      - §9.2 **最小权限账号**：凭据本身权限受限，插件拿到也做不了超额操作（比藏起来有效）
 *      - §9.7 **纳管白名单**（厂商 + 型号 + IP 段）：即使有凭据也只能打白名单内设备
 *      - §9.8 **鉴权与读写分级**：持有凭据不等于获得写权限
 *      - §9.1 **审计主体化**：who = 发起方 + 会话 id + message-id，由核心在写通道补齐，
 *        插件**无法伪造**
 *
 *    一句话：**接口负责"不递刀"，§9 负责"递了刀也伤不了人"。两者防的不是同一件事，都不能省。**
 */
interface CoreContext {

    /** 本插件的描述符（只读）。 */
    val descriptor: PluginDescriptor

    /** 本插件的独立配置命名空间。 */
    val config: PluginConfig

    /** 日志/审计出口。**who 由核心补全**（发起方 + 会话 id + message-id），插件无需也无法伪造。 */
    val audit: AuditSink

    /**
     * 申请一个受管执行器。
     *
     * ⚠️ 核心在 onStop 时强制关闭它，并取消其中全部任务。
     *    插件【不需要】（也无法）自己 shutdown —— 它拿不到底层 ExecutorService。
     */
    fun newExecutor(name: String): ManagedExecutor

    /**
     * 申请一个受管目录监听器（§6.3 要求的第二类受管资源）。
     *
     * ⚠️ 插件**不得**自行创建裸 `WatchService`：它内部持有线程，
     *    卸载后无法被核心回收，且会通过闭包阻止 ClassLoader 回收（§6.3）。
     */
    fun newWatchService(name: String): ManagedWatchService

    /**
     * 获取一个受管设备会话（§6.3 要求的第三类受管资源）。
     *
     * ⚠️ 会话的建立/复用/串行化全由核心决定：同一 [com.nmlite.southbound.model.DeviceRef]
     *    的多次调用**返回同一底层会话**（§9.6 每设备单会话复用）。
     *    插件拿到的只是"可用它收发 RPC"的门面，拿不到连接本身。
     *
     * @param purpose 用途描述，进审计与日志，便于定位"谁在打这台设备"。
     */
    suspend fun acquireSession(
        dev: com.nmlite.southbound.model.DeviceRef,
        purpose: String,
    ): ManagedSession

    /**
     * 查询能力注册表。
     *
     * ⚠️ 返回 null 表示"当前无提供方"，这是【正常情况】而非错误
     *    （§6.2：不支持交叉的设备不注册该能力即可）。
     *    调用方拿到 null 后应当降级或报"能力不可用"，
     *    而不是拿到一个抛 NotImplementedError 的空实现。
     */
    fun <T : Any> capabilities(capability: Class<T>): T?

    /** 当前插件声明的、已满足的依赖能力。 */
    fun requireCapability(name: String): Capability?
}

/**
 * 审计出口（§9.1）。
 *
 * ⚠️ 【append-only，且 who 由核心补全】。
 *    这里只暴露 append，不暴露 read/modify/delete —— 审计的价值在于不可篡改。
 *
 *    §9.1 明确要求 who = **发起方身份 + 会话 id + RPC message-id**，
 *    而不是只记设备侧会话（长会话复用会掩盖发起方）。
 *    插件无法伪造这些字段，因为它们由核心在写通道上补全。
 */
interface AuditSink {
    fun append(event: AuditEvent)
}

/**
 * 审计事件。
 *
 * ⚠️ [subject] 是 §9.1 的"主体化"设计，由核心在调用点补齐：
 *    插件只能描述"我做了什么"，"我是谁"由核心写。
 */
data class AuditEvent(
    /** 动作，如 "cross.add" / "plugin.load"。 */
    val action: String,
    /** 结果，如 "ok" / "failed"。 */
    val result: String,
    /** 补充细节（如设备名、端口）。**不得放凭据**。 */
    val detail: Map<String, String> = emptyMap(),
)

/**
 * 插件 SPI（§6.3）。
 *
 * ⚠️ 生命周期回调的**约定**（加载器会按此顺序调用，实现者必须能容忍中途失败）：
 *
 * ```
 * 装载：[onLoad] → [onStart]
 * 卸载：[onStop] → （核心回收受管资源）→ [onUnload] → 关闭 ClassLoader
 * 重载：卸载 → 用新 jar 重新装载
 * ```
 *
 * 【实现约束】
 *  - [onLoad] 应当只做"准备"（读配置、建对象），不要启动线程或发起 IO。
 *  - [onStart] 才是"开跑"（申请受管资源、注册周期任务）。
 *  - [onStop] 必须能在 [onStart] 未成功的情况下被调用（半启动状态），
 *    即：任何在 onStart 里申请的东西都要能被 onStop 处理，哪怕 onStart 中途抛了。
 *    这是热插拔可靠性的关键——否则一次失败的启动会留下无法回收的残留。
 *  - [onUnload] 是最后的清理点，此后本插件的类将由 ClassLoader 关闭而回收。
 *    **不得**在此之后留下任何指向插件的引用（含线程、监听器、静态注册）。
 */
interface Plugin {

    /** 插件描述符（§6.2）。生命周期内应保持稳定。 */
    val descriptor: PluginDescriptor

    /** 装载：读配置、建对象。不启动线程、不发 IO。 */
    fun onLoad(ctx: CoreContext)

    /** 启动：申请受管资源、开始工作。 */
    fun onStart()

    /** 停止：停止工作。**核心随后会强制回收受管资源**，此处无需也无法自行 shutdown。 */
    fun onStop()

    /** 卸载前的最后清理。此后不得留任何指向本插件的引用。 */
    fun onUnload()
}

/**
 * 内部工具：幂等开关。
 *
 * ⚠️ 供核心实现受管资源时复用 —— 卸载路径必须幂等，因为
 *    "reload 失败后再 unload"、"卸载请求重试"都会重复触碰同一资源。
 */
internal class IdempotentGuard {
    private val closed = AtomicBoolean(false)
    fun runOnce(block: () -> Unit): Boolean {
        if (!closed.compareAndSet(false, true)) return false
        block()
        return true
    }
}
