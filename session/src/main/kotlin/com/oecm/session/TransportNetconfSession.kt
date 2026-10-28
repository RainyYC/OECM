/*
 * OECM — session
 * NetconfSession 的传输层实现（NetconfTransport → NetconfSession）
 *
 * ============================================================================
 * 【本文件为什么在 session 模块，而不是在装配层 app】
 *
 * 这是一处**架构归位**（t14）。原先这个类在 `app/Adapters.kt` 里，当时的理由是
 * "让 app 作为组合根提供适配器"。但该理由在本仓的依赖关系下**不成立**：
 *
 *   - `NetconfSession` 是 **session 模块自己的接口**（见 [NetconfSession] 的 KDoc）；
 *   - 而 `session/build.gradle.kts` **已经依赖 southbound**
 *     （`implementation(project(":southbound"))`，因为写路径要用 [Reply]/[Rpc]
 *      以及会话建立需要传输抽象）；
 *
 *   ⇒ 端口（NetconfSession）与适配器（本类）在模块层面**从来就不存在分离**，
 *     把它们分置两个模块只是把一个内聚的东西拆开。后果是具体的：
 *     **任何第二个消费 session 的地方都得再写一遍同一个适配器**
 *     （这正是"接缝缺口清单"会持续变长的原因）。
 *
 *  ⚠️ 归位**不改变**依赖方向：session 依赖 southbound 是既有事实，
 *     本文件没有新增任何依赖边。
 * ============================================================================
 * 【一条容易在重构中被"简化掉"的语义：sessionId 必须带"本进程内唯一"的成分】
 *
 *  §9.1 的 who = 发起方身份 + **会话 id** + RPC message-id。
 *  若 sessionId 直接用**设备侧**的会话号（或干脆用设备地址），那么：
 *
 *    长会话复用会让多个人共享同一个 sessionId → **掩盖发起方**。
 *
 *  这正是 §9.1 那句话（"不可只记设备侧会话——长会话复用会掩盖发起方"）要防的形态。
 *  故本类的默认 sessionId 是 `sess-<进程内自增序号>@<设备>`：
 *    - 自增序号保证**同一进程内每次建链都不同**（重连后新旧会话可分辨）；
 *    - 设备标识保证跨设备的可读性（排障时一眼看出是哪台设备）。
 *
 *  ⚠️ 这不是"美化 id"，而是审计可归因性的前提；也不要为了好看把它简化成设备名。
 *     [allocateSessionId] 是唯一的默认取值来源，测试直接钉住它的两条性质。
 * ============================================================================
 */
package com.oecm.session

import com.oecm.plugin.Reply
import com.oecm.plugin.Rpc
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.transport.NetconfTransport
import java.time.Clock
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 会话已关闭却被继续使用。
 *
 * ⚠️ 用显式异常类型而不是让底层传输去报错，理由：底层报文错误（如 "channel closed"）
 *    会被上层当成**设备侧故障**，从而触发"丢弃会话并重连"——而真实原因是调用方
 *    用了一条已关闭的会话。两者处置完全不同（前者该重连，后者是调用方的 bug）。
 *    在类型上分开，才不会让调用方的 bug 伪装成设备抖动（§9.6 的失败降级会说谎）。
 */
class SessionClosedException(message: String) : IllegalStateException(message)

/**
 * 把 [NetconfTransport] 适配成会话层的 [NetconfSession]。
 *
 * 生命周期：
 *  - 构造即视为"已建链"（[openedAt] = 构造时刻）。**真正的建链由传输层的构造完成**
 *    （调用方负责建 [NetconfTransport]），本类不再单设 connect()：
 *    多一个"已构造但未连接"的中间态，就多一处"忘了连接"的静默失败。
 *  - [close] 幂等：重复调用不得再碰一次传输层（重连路径与整体关闭路径都会碰到它）。
 *
 * @param device 设备引用（不透明；本类不解析它）。
 * @param transport 真实传输层（southbound）。构造它的人负责凭据与主机密钥策略（§9.2 / §9.7）。
 * @param clock 可注入时钟（测试要断言时间戳语义，不允许实现里 [Instant.now] 硬编码）。
 * @param sessionId 会话标识；默认由 [allocateSessionId] 生成（**不要**在调用点手写
 *   设备名之类的东西，理由见文件头）。
 */
class TransportNetconfSession(
    override val device: DeviceRef,
    private val transport: NetconfTransport,
    private val clock: Clock = Clock.systemUTC(),
    sessionId: String = allocateSessionId(device),
) : NetconfSession {

    private val closed = AtomicBoolean(false)

    init {
        require(sessionId.isNotBlank()) {
            "sessionId 不得为空：它是 §9.1 审计 who 的一部分，空值会让'这条 RPC 走了哪个连接'无从回答"
        }
    }

    override val sessionId: String = sessionId

    /** 建链时刻（构造即建链，见类 KDoc）。 */
    override val openedAt: Instant = Instant.now(clock)

    /**
     * 最后一次**成功收到回复**的时刻（墙钟，供审计与展示）。
     *
     * ⚠️ 只在 rpc 成功返回后更新：失败的那次不算"用过"——把它算进去会让
     *    "设备已不可达"这件事看起来像"最近刚用过"，从而推迟重建（§9.6）。
     *
     * ⚠️ 会话仲裁器也会刷新它（[SessionArbiter] 在每次成功下发后用**自己的**时钟赋值）。
     *    保留公开 setter 是为了那个既有用法；不要让本类成为它的唯一写入方。
     *    ⚠️ 空闲判定**不用**本字段：墙钟会被 NTP 回拨，仲裁器用单调时钟
     *    （`DeviceState.lastUseNanos`）判空闲，本字段只服务审计时间戳与展示。
     */
    override var lastUsedAt: Instant = openedAt

    override val isOpen: Boolean get() = !closed.get()

    /**
     * 发起一次 RPC。
     *
     * @throws SessionClosedException 会话已关闭。**不得静默成功**：
     *   一条已关闭的会话上"收到回复"是自相矛盾的结论，而静默会让调用方
     *   在一条死连接上继续做写操作（§9.5 的写记账会把它们记成成功）。
     */
    override suspend fun rpc(request: Rpc): Reply {
        if (closed.get()) {
            throw SessionClosedException(
                "会话已关闭（sessionId=$sessionId，设备=${device.opaqueId}）：" +
                    "不得在已关闭的会话上收发 RPC —— 这属于调用方用错生命周期，不是设备故障。" +
                    "请向会话仲裁器重新申请会话（§9.6 会按同一设备复用/重建）。",
            )
        }
        // ★ 原始报文旁路（见 RpcTrace 文件头）：
        //   sink == null 时**什么都不做**（只有这一次 volatile 读）。
        //   ⚠️ 它只观察：下面的返回值与**异常语义一字未改**（异常原样抛出）。
        val trace = RpcTrace.sink
        if (trace == null) {
            val reply = transport.rpc(request)
            lastUsedAt = Instant.now(clock)
            return reply
        }
        // 事件形状（两条路径各发一次，不重复）：
        //   · 成功：OUT（无 error）→ IN（带 elapsed）
        //   · 失败：**只有** OUT（带 error），没有 IN —— 没有回复就是没有回复
        val outAt = Instant.now(clock)
        val outXml = request.xml
        return try {
            val reply = transport.rpc(request)
            val elapsedMs = java.time.Duration.between(outAt, Instant.now(clock)).toMillis()
            trace(
                RpcTrace.Event(
                    direction = RpcTrace.Direction.OUT,
                    deviceId = device.opaqueId,
                    sessionId = sessionId,
                    messageId = RpcTrace.messageIdOf(outXml),
                    xml = outXml,
                    bytes = outXml.toByteArray(Charsets.UTF_8).size,
                    elapsedMs = null,
                    at = outAt,
                ),
            )
            trace(
                RpcTrace.Event(
                    direction = RpcTrace.Direction.IN,
                    deviceId = device.opaqueId,
                    sessionId = sessionId,
                    messageId = RpcTrace.messageIdOf(reply.xml),
                    xml = reply.xml,
                    bytes = reply.xml.toByteArray(Charsets.UTF_8).size,
                    elapsedMs = elapsedMs,
                    at = Instant.now(clock),
                ),
            )
            lastUsedAt = Instant.now(clock)
            reply
        } catch (t: Throwable) {
            // ⚠️ 失败也要留痕：设备没回时，"报文层面"不能是空白。
            trace(
                RpcTrace.Event(
                    direction = RpcTrace.Direction.OUT,
                    deviceId = device.opaqueId,
                    sessionId = sessionId,
                    messageId = RpcTrace.messageIdOf(outXml),
                    xml = outXml,
                    bytes = outXml.toByteArray(Charsets.UTF_8).size,
                    elapsedMs = null,
                    at = outAt,
                    error = "${t::class.simpleName}: ${t.message ?: ""}".removeSuffix(": ").removeSuffix(":"),
                ),
            )
            throw t
        }
    }

    /**
     * 关闭底层连接。**幂等**：第二次调用不再触碰传输层。
     *
     * ⚠️ 先置标志再关传输层：若传输层的 close 抛异常，本会话也已经是"已关闭"状态，
     *    不会让下一次 close 再关一遍（关闭路径必须能重复触碰）。
     *    异常本身**向上传播**——"关不掉"是需要被看见的事实，
     *    由调用方（整体关闭路径）决定是继续收尾还是上报，而不是在这里静默吞掉。
     *    ⚠️ 但调用方应当把它当作**尽力而为**：一条会话关不掉不应当中断整批回收
     *    （同 session 模块 `ManagedResourceRegistry` 的批量回收口径）。
     */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        transport.close()
    }

    override fun toString(): String =
        "TransportNetconfSession(sessionId=$sessionId, device=${device.opaqueId}, isOpen=$isOpen)"

    companion object {
        /**
         * 进程内会话序号。
         *
         * ⚠️ 只用于**标识**，不承担任何同步或资源语义：它唯一的作用是让同一进程内
         *    的两次建链拿到不同的 id（见文件头对 §9.1 的说明）。
         */
        private val SEQ = AtomicLong(0)

        /**
         * 生成默认 sessionId：`sess-<序号>@<设备>`。
         *
         * 两条性质（测试逐条钉住，重构时不要"简化"掉）：
         *  1. **进程内唯一**：两个会话的 id 必然不同（同一设备重连也算新会话）；
         *  2. **可归因**：id **不只是**设备侧会话号/设备名，含进程内序号，
         *     故"长会话复用"不会让多个发起方共用一个 id（§9.1）。
         */
        fun allocateSessionId(device: DeviceRef): String =
            "sess-" + SEQ.incrementAndGet() + "@" + device.opaqueId
    }
}
