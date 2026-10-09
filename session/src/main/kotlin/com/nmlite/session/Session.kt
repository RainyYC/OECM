/*
 * NMLite — session
 * 会话抽象（§6.2 / §5.1 / §9.6）
 *
 * ⚠️ 本模块存在的理由（§6.2 原文，这是约束推理而非设计偏好）：
 *    若允许插件自建 SSH 连接，则 §9 的 NFR 会同时失效——
 *      - 单设备单会话复用无法保证
 *      - 串行化无法保证（两个插件同时打同一台 OXC 即触发 21001899）
 *      - 写审计必然漏（审计挂核心的写通道，插件自己发的 RPC 核心看不见）
 *    故会话一律由核心开、由核心仲裁；插件只能经 CoreContext 拿到【受管会话】。
 *
 * ⚠️ 这里的接口是【fake 可替换点】（§5.1「无设备开发路径」）：
 *    真实 SSH 属 P3/P5，本阶段只提供接口 + fake 实现。
 *    §5.1 原话：把 NETCONF 传输抽象为接口后，解析器/检查项/判据逻辑的单测
 *    可注入 fake transport → 无需设备即可完成全部开发。
 */
package com.nmlite.session

import com.nmlite.plugin.Rpc
import com.nmlite.plugin.Reply
import com.nmlite.southbound.model.DeviceRef
import java.time.Instant

/**
 * 一条到设备的 NETCONF 会话。
 *
 * ⚠️ 与 plugin-api 的 `ManagedSession` 的分工：
 *    - 本接口是【核心内部】的会话视图，含生命周期与使用统计（核心仲裁器需要）
 *    - `ManagedSession` 是【插件侧】的受管视图，只暴露收发与 sessionId
 *    插件永远拿不到本接口，因为本接口的实现持有底层连接（§6.3 泄漏防线）。
 */
interface NetconfSession : AutoCloseable {

    /**
     * 会话标识，供日志与审计使用。
     *
     * ⚠️ §9.1：审计的 who = 发起方身份 + **会话 id** + RPC message-id。
     *    只记设备侧会话会掩盖发起方——长会话复用让多个人共享一个 sessionId，
     *    所以本字段必须与发起方一起记，不能单独承担 who 的全部含义。
     */
    val sessionId: String

    val device: DeviceRef

    /** 建链时刻（供空闲重连与诊断使用）。 */
    val openedAt: Instant

    /**
     * 最后一次成功收到回复的时刻。
     *
     * ⚠️ 空闲重连（§9.6）的判定依据。
     *    ⚠️ [待验] §11 C1：SSH 空闲超时值未经真机确认（设备多久踢空闲会话未知）。
     *    本字段是判定输入，超时值见 [SessionConfig.idleTimeout]。
     */
    var lastUsedAt: Instant

    /** 会话是否仍可用。false 时仲裁器必须丢弃并重建（不得复用已死会话）。 */
    val isOpen: Boolean

    /** 发起一次 RPC 并等待回复。 */
    suspend fun rpc(request: Rpc): Reply

    /** 关闭底层连接。必须幂等——重连路径与整体关闭路径都会碰到它。 */
    override fun close()
}

/**
 * 会话工厂。真实实现（SSH）由 `SouthboundProvider` 插件在 P3/P5 提供；
 * 本阶段用 fake 实现跑单测（§5.1）。
 *
 * ⚠️ 这是**唯一**允许建链的地方。把建链能力收拢到一个接口，是为了让
 *    「谁在开连接」这件事可审查 —— §6.2 的红线正建立在"插件结构上无法建链"之上。
 */
fun interface SessionFactory {
    /** 建立一条新会话。失败应抛异常，由仲裁器转换为 per-device 失败（§9.6）。 */
    suspend fun open(device: DeviceRef): NetconfSession
}
