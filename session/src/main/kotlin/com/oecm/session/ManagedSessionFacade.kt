/*
 * OECM — session
 * 受管会话门面（plugin-api 的 ManagedSession 适配）
 *
 * ============================================================================
 * 为什么核心要提供这个门面，而不是把内部会话对象交出去
 * ============================================================================
 * §6.3 的泄漏防线有三类受管资源（受管 executor、受管 WatchService、**受管会话**）。
 * 会话这一类不能少：它持有 SSH 连接与线程，插件若自建，卸载后既无法被核心回收，
 * 又通过引用阻止 ClassLoader 回收类。
 *
 * ⚠️ 与 plugin-api 的契约（Lead 在 8a1339c 补）对应关系：
 *  - 同一 [DeviceRef] 的多次 `acquireSession` → **返回同一底层会话**
 *    （§9.6 每设备单会话复用）。本类不缓存自己的副本，一律经
 *    [SessionArbiter.rpc] 转发 —— 缓存会让"复用同一会话"变成"复用了同一个门面
 *    但底层可能已被重连换掉"，那是最难查的一类 bug。
 *  - 串行化由核心保证，调用方无需加锁。
 *  - `rpc` 【不得】成为写操作的旁路 → 由 [WriteRpcClassifier] 拒绝（§9.1/§9.5）。
 * ============================================================================
 */
package com.oecm.session

import com.oecm.plugin.ManagedSession
import com.oecm.plugin.Reply
import com.oecm.plugin.Rpc
import com.oecm.southbound.model.DeviceRef
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 某插件持有的受管会话租约。
 *
 * ⚠️ 生命周期：租约登记在 [ManagedResourceRegistry] 的插件名下，
 *    该插件 onStop 时被核心强制回收（§6.3）。回收后租约【失效】，
 *    调用 [rpc] 抛异常而**不是**静默重建一个新会话——
 *    静默重建会让"卸载后的插件线程仍在打设备"这种事故变成无痕的。
 *
 * ⚠️ 关闭租约**不关闭底层会话**：底层会话由仲裁器统一管理，
 *    多个插件可能共用同一台设备的同一会话（这正是"每设备单会话"的含义）。
 *    把租约关闭等同于关连接，会让插件 A 的卸载中断插件 B 的工作。
 */
internal class ManagedSessionFacade(
    override val device: DeviceRef,
    private val arbiter: SessionArbiter,
    private val pluginId: String,
    private val registry: ManagedResourceRegistry,
    private val writeChannel: WriteChannel,
    /** 用途描述，进审计与日志（Lead 的契约要求）。 */
    private val purpose: String,
) : ManagedSession {
    private val closed = AtomicBoolean(false)

    override val resourceKind: String get() = ManagedSession.KIND

    /**
     * 会话 id。
     *
     * ⚠️ §9.1 的 who 需要它。取的是**当前**底层会话的 id——
     *    若发生空闲重连，这里会变成新 id，这正是审计想要的
     *    （它记录"这条 RPC 走的是哪个连接"）。
     *
     * ⚠️ 当前会话已被丢弃时（失败/重连中）**回退到最近一次下发的会话 id**：
     *    审计要记的是"那条 RPC 走了哪个连接"，而失败后 currentSessionId 变 null，
     *    直接返回 "none" 会把可对账的信息丢掉。只有在从未下发过时才返回 "none"
     *    （文案刻意不是 "unknown"：它是"确实还没有会话"，不是"我们不知道"）。
     */
    override val sessionId: String
        get() =
            arbiter.currentSessionId(device)
                ?: arbiter.lastCall(device)?.sessionId
                ?: "none"

    /**
     * 最近一次经本设备下发的调用凭证（会话 id + message-id）。
     *
     * ⚠️ 这是 §9.1 who 三要素里"会话 id + message-id"的取值口：
     *    插件经 [ManagedSession.rpc] 只拿到 [Reply]（契约冻结，不含 message-id），
     *    故核心适配层在转发之后用本方法补齐 who，而**不让插件自报**
     *    （自报的 id 无法对账，§9.1 的注释已说明）。
     */
    fun lastCall(): SessionCall? = arbiter.lastCall(device)

    /** 租约是否仍有效。 */
    val isActive: Boolean get() = !closed.get()

    override suspend fun rpc(request: Rpc): Reply {
        if (closed.get()) {
            throw DirectWriteForbiddenException(
                "受管会话租约已回收（插件 $pluginId，设备 $device，用途 $purpose）：" +
                    "插件 onStop 后不得再下发 RPC（§6.3 泄漏防线）",
            )
        }
        // ⚠️ 写类报文一律拒绝：只允许经 WriteChannel（§9.1 审计不可绕过 / §9.5 candidate）。
        if (WriteRpcClassifier.isWrite(request.xml)) {
            throw DirectWriteForbiddenException(
                "ManagedSession.rpc 不允许下发写类 RPC（设备 $device，用途 $purpose）：" +
                    "写路径必须走 WriteChannel —— 它承载 candidate + confirmed-commit、" +
                    "备份回滚与强制审计（§9.1 / §9.5）",
            )
        }
        return arbiter.rpc(device, request).reply
    }

    override fun closeManaged() {
        if (!closed.compareAndSet(false, true)) return // 幂等
        // 只注销租约，不动底层会话（见类注释）。
        registry.forgetLease(pluginId, this)
    }
}

/**
 * 供上层（app / host 适配层）申请的会话门面工厂。
 *
 * ⚠️ 它**不实现** plugin-api 的 `CoreContext`：`CoreContext` 是插件侧接口，
 *    由 plugin-loader 提供实现（那里才知道"当前是哪个插件在调用"）。
 *    本类提供的是"给定 pluginId 申请受管会话"这一能力，
 *    由 loader 的实现转发过来，避免本模块依赖 loader（依赖方向见 DOC-EXCHANGE R10）。
 */
class ManagedSessionFactory(
    private val arbiter: SessionArbiter,
    private val registry: ManagedResourceRegistry,
    private val writeChannel: WriteChannel,
) {
    /**
     * 为某插件取得受管会话。
     *
     * ⚠️ 返回的门面**每次调用都是新对象**，但底层会话是同一个
     *    （§9.6 每设备单会话复用）。这是刻意的：
     *    门面是"某插件的租约"，注册表需要按插件回收它；
     *    而会话是设备级资源，必须跨插件复用。
     *    若让 acquireSession 也返回同一个门面对象，就无法表达
     *    "插件 A 的租约到期但插件 B 的租约仍有效"。
     */
    fun acquire(
        pluginId: String,
        device: DeviceRef,
        purpose: String,
    ): ManagedSession {
        val facade =
            ManagedSessionFacade(
                device = device,
                arbiter = arbiter,
                pluginId = pluginId,
                registry = registry,
                writeChannel = writeChannel,
                purpose = purpose,
            )
        registry.register(pluginId, facade)
        return facade
    }
}
