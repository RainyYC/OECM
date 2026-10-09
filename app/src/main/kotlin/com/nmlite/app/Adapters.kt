/*
 * NMLite — app
 * 跨模块适配器（装配层的"胶水"）
 *
 * ============================================================================
 * 【为什么这里会有"适配器"这种东西】
 *
 * 依赖方向（DOC-EXCHANGE R10）定死了 host / session / plugin-loader 是**兄弟**，
 * 互相不得依赖。兄弟之间要互相说话，只能在装配层（本模块）转接：
 *
 *   plugin-loader  ──需要──▶ SessionProvider（它的接口，实现在 app）
 *   session        ──需要──▶ WriteAuditSink（它的接口，实现在 app）
 *   session        ──需要──▶ NetconfSession（它的接口，实现在 app）
 *   southbound     ──提供──▶ NetconfTransport（真实传输层）
 *
 * ⚠️ 【这些适配器是"接缝缺口"的清单，不是设计偏好】
 *    理想情况下 session 模块自己应当有 "NetconfTransport → NetconfSession" 与
 *    "SessionProvider" 的适配；它们不在那里的原因见每条注释。
 *    本模块把它们写在这里并**上报 lead**，而不是去改别人模块（写范围纪律）。
 *    一旦 session 侧补上，这里应当退化成一行转发。
 * ============================================================================
 */
package com.nmlite.app

import com.nmlite.host.audit.Actor
import com.nmlite.host.audit.CoreAuditSink
import com.nmlite.host.audit.PluginSubjects
import com.nmlite.host.audit.Subject
import com.nmlite.host.security.CredentialStore
import com.nmlite.host.security.DeviceCredential
import com.nmlite.plugin.AuditEvent
import com.nmlite.plugin.AuditSink
import com.nmlite.plugin.ManagedSession
import com.nmlite.plugin.Reply
import com.nmlite.plugin.Rpc
import com.nmlite.plugin.loader.SessionProvider
import com.nmlite.session.ManagedSessionFactory
import com.nmlite.session.NetconfSession
import com.nmlite.session.SessionFactory
import com.nmlite.session.WriteAuditRecord
import com.nmlite.session.WriteAuditSink
import com.nmlite.session.WriteSubject
import com.nmlite.southbound.model.DeviceRef
import com.nmlite.southbound.transport.NetconfTransport
import com.nmlite.southbound.transport.netconf.HostKeyPolicy
import com.nmlite.southbound.transport.netconf.NetconfConnectConfig
import com.nmlite.southbound.transport.netconf.NetconfSshTransport
import java.time.Clock
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 把 [NetconfTransport] 适配成会话层的 [NetconfSession]。
 *
 * ⚠️ 接缝缺口 #1：session 模块只有 [NetconfSession] 接口，**没有任何实现**
 *    （真实 SSH 属 P3 的 southbound/transport 成员）。装配层必须提供它，
 *    否则会话仲裁器无法建链。这是"接线"而不是业务，故放在 app。
 *
 * ⚠️ [sessionId] 的取值：审计（§9.1）的 who 需要它，且必须**能区分"这条 RPC 走了哪个连接"**。
 *    故用"进程内自增序号 + 设备"而不是设备地址本身——同一台设备重连后是新会话，
 *    审计要能看出这一点（否则"长会话复用掩盖发起方"的问题会以另一种形式回来）。
 */
internal class TransportNetconfSession(
    override val device: DeviceRef,
    private val transport: NetconfTransport,
    private val clock: Clock = Clock.systemUTC(),
    sessionId: String = "sess-" + SEQ.incrementAndGet() + "@" + device.opaqueId,
) : NetconfSession {

    private val closed = AtomicBoolean(false)

    override val sessionId: String = sessionId

    override val openedAt: Instant = Instant.now(clock)

    override var lastUsedAt: Instant = openedAt

    override val isOpen: Boolean get() = !closed.get()

    override suspend fun rpc(request: Rpc): Reply {
        val reply = transport.rpc(request)
        lastUsedAt = Instant.now(clock)
        return reply
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) transport.close()
    }

    companion object {
        private val SEQ = AtomicLong(0)
    }
}

/**
 * 默认的 [SessionFactory]：从**环境变量/凭据库**取凭据后建真实 SSH 连接。
 *
 * ⚠️ §9.2 的执行点：凭据只从这两处来。构造 [NetconfConnectConfig] 时不可避免
 *    要把口令变成 String（那是 southbound 冻结的签名），故这里**用完立刻擦除**
 *    中间 CharArray；String 本身的不可擦除性见 SecurityTest 的诚实性断言
 *    （"同进程代码可以拿到凭据"——这不是安全边界）。
 *
 * ⚠️⚠️ 【对端身份：未配置信任锚 ⇒ **拒绝连接**，不得退回"不校验"】
 *    t12 把传输层的默认值改成 fail-closed（`HostKeyPolicy.KnownHosts(~/.ssh/known_hosts)`），
 *    修的是"中间人可冒充设备"这个缺口：§9.2（最小权限账号）管"认证后能干什么"、
 *    §9.7（白名单）管"连哪些地址"，**两者都拦不住中间人**。
 *    故装配层不许"悄悄不校验"：配置没给信任锚时直接抛可读错误（见 [open]）。
 *    这是刻意的"不方便"：把口令交给谁，必须由运维显式回答一次。
 *
 * ⚠️ [NetconfHostKeyException] 必须**原样透出**，绝不能被压成一句"连接失败"：
 *    它的 message 里带对端指纹与**可直接粘进 known_hosts 的一行**，运维照着做即可；
 *    而且它的正确处置是"停下核对"（按中间人处置），不是重试——
 *    与"连不上/超时"（该重试）是**不同事件**（见该异常的 KDoc 表格）。
 *    本类不做任何重试，也不包装它的信息。
 */
internal class CredentialSessionFactory(
    private val env: Map<String, String>,
    private val clock: Clock,
    /**
     * 真机路径的对端信任锚。**null = 未配置 ⇒ 拒绝连任何设备**（见类注释）。
     *
     * ⚠️ 不要给它一个"不校验"的默认值来换取"能连上"——那正是 t12 修掉的缺口。
     */
    private val hostKeyPolicy: HostKeyPolicy?,
    private val credentialProvider: ((DeviceRef) -> DeviceCredential?)? = null,
    private val port: Int = NetconfConnectConfig.DEFAULT_PORT,
) : SessionFactory {

    override suspend fun open(device: DeviceRef): NetconfSession {
        val cred = credentialProvider?.invoke(device)
            ?: CredentialStore.fromEnvironment(device.opaqueId) { env[it] }
            ?: throw ConfigException(
                "设备 ${device.opaqueId} 没有凭据：§9.2 要求凭据经**环境变量或凭据库**注入，不得落在配置文件里。" +
                    "环境变量命名约定见 CredentialStore.fromEnvironment " +
                    "（NMLITE_DEVICE_<HOST>_USERNAME / _PASSWORD，HOST 中的 . : - 换成下划线并大写）。" +
                    "注意：命名约定本身是 host 模块的**待确认项**（见其 KDoc），若运维已有约定需先对齐。",
            )
        val chars = cred.password.revealForSessionUse()
        val plain = try {
            String(chars)
        } finally {
            chars.fill('\u0000')
        }
        val policy = hostKeyPolicy ?: throw ConfigException(
            "设备 ${device.opaqueId} 无法建连：**对端主机密钥的信任锚未配置**。" +
                "必须显式给出一个（三者互斥）：" +
                "${ConfigKeys.HOSTKEY_KNOWN_HOSTS}=<known_hosts 路径>（推荐，与 OpenSSH 一致）、" +
                "${ConfigKeys.HOSTKEY_FINGERPRINTS}=SHA256:...（多个用逗号分隔）、" +
                "${ConfigKeys.HOSTKEY_TOFU}=<TOFU 信任库路径>（首次信任并落盘，适合首次纳管）。" +
                "⚠️ 不会退回'不校验对端'：§9.2 的最小权限账号与 §9.7 的纳管白名单" +
                "都拦不住中间人——把口令交给谁，只能靠这项校验回答。" +
                "若这是开发/演示环境，请显式使用 HostKeyPolicy.InsecureAcceptAnyHostKey" +
                "（名字里就写着不安全，且每条连接都会打 WARN）。",
        )
        val transport = NetconfSshTransport(
            NetconfConnectConfig(
                host = device.opaqueId,
                port = port,
                username = cred.username,
                password = plain,
                hostKeyPolicy = policy,
            ),
        )
        return TransportNetconfSession(device, transport, clock)
    }
}

/**
 * 把 session 模块的 [SessionProvider] 接到 [ManagedSessionFactory] 上。
 *
 * ⚠️ 接缝缺口 #2：`SessionProvider.acquire(dev, purpose)` **不携带 pluginId**，
 *    而 `ManagedSessionFactory.acquire(pluginId, dev, purpose)` 需要它做租约登记。
 *    按插件回收**由 loader 自己的 resourceTable 完成**（见 PluginContext.acquireSession），
 *    故这里用固定的核心代持键：session 侧的登记只服务"核心整体回收"。
 *    若将来 session 要给插件级回收，需要 loader 把 pluginId 透传下来（属契约变更）。
 */
internal class CoreSessionProvider(private val sessions: ManagedSessionFactory) : SessionProvider {

    override suspend fun acquire(dev: DeviceRef, purpose: String): ManagedSession =
        sessions.acquire(CORE_LEASE_OWNER, dev, purpose)

    companion object {
        /** session 侧租约的 owner 键。核心代持，见类注释。 */
        const val CORE_LEASE_OWNER: String = "core"
    }
}

/**
 * 把 session 的写审计（[WriteAuditSink]）接到 host 的审计出口（[CoreAuditSink]）。
 *
 * ⚠️ §9.1 的 who 三要素（主体 + 会话 id + message-id）在这里补齐：
 *    session 只产生"谁在什么会话下发过什么"，落盘与主体编码是 host 的事。
 *
 * ⚠️ 【曾经的接缝缺口 #3 已消失】session 的 `WriteSubject.Plugin.jobId` 可空，
 *    而 host 的 `Subject.Plugin.jobId` 曾经**必填** ⇒ 那时只能降级成
 *    `system:plugin-write:<id>`（把插件伪装成系统主体）。
 *    t10 已把 `jobId` 改为可空（null 明确表示"本次不隶属任何作业"），
 *    故这里**直接**用 `Subject.Plugin(pluginId, jobId)`：
 *    主体类型如实反映"是插件做的"，不伪造作业名，也不再把插件写成 System。
 */
internal class AuditWriteSink(private val core: CoreAuditSink) : WriteAuditSink {

    override fun record(record: WriteAuditRecord) {
        val messageId = record.messageIds.singleOrNull()
        val actor = Actor(
            subject = subjectOf(record.subject),
            // Actor 强制"会话与 message-id 同进同出"：只有一个 message-id 时才有可对齐的通道。
            sessionId = if (messageId != null) record.sessionId else null,
            rpcMessageId = messageId?.toString(),
        )
        core.appendWithActor(
            actor = actor,
            action = record.action,
            result = record.result,
            detail = record.detail + buildMap {
                put("device", record.device.opaqueId)
                put("sessionId", record.sessionId)
                put("subject", record.subject.describe())
                if (record.messageIds.isNotEmpty()) {
                    put("messageIds", record.messageIds.joinToString(","))
                }
            },
        )
    }

    private fun subjectOf(subject: WriteSubject): Subject = when (subject) {
        is WriteSubject.User -> Subject.User(subject.id)
        is WriteSubject.System -> Subject.System(subject.jobId)
        // jobId 直接透传（可空）：null = "本次写不隶属任何作业"，这是**确定的事实**，
        // 不是"不知道"。伪造一个作业名会让审计读者以为存在一个可追的作业。
        is WriteSubject.Plugin -> Subject.Plugin(subject.pluginId, subject.jobId)
    }
}

/**
 * 审计出口的**主体化**转发：把插件事件的 detail 里的主体还原成 [Subject.Plugin]。
 *
 * ⚠️ 为什么需要它（这是 t10 那条缺陷的"消费侧"）：
 *    加载器交给插件的是 ScopedAuditSink，它把插件身份写进
 *    `detail[PluginAuditKeys.PLUGIN]`（核心写死，插件不可伪造）。
 *    但 detail 只是**相关标签**——按主体查审计（§9.1 的 who）时看的是 `AuditRecord.actor.subject`。
 *    若这里直接把事件转给 [CoreAuditSink]，落盘记录的 subject 会是核心自己的默认 Actor
 *    （`system:core`），于是"这条审计是哪个插件做的"只能靠翻 detail —— 正是缺陷的形态。
 *    故装配层必须做这一步还原（`PluginSubjects.fromDetail` 是 host 提供的唯一反解口）。
 *
 * ⚠️ 反解不出来时（非插件事件）**保持核心自己的主体**，不得退化成某个 "core" 占位主体。
 */

internal class SubjectAwareAuditSink(private val core: CoreAuditSink) : AuditSink {

    override fun append(event: AuditEvent) {
        val plugin = PluginSubjects.fromDetail(event.detail)
        if (plugin == null) {
            // 非插件事件（核心自己的事件）：用核心的默认主体，不做任何猜测。
            core.append(event)
            return
        }
        // 会话 id / message-id：插件事件不经 API 通道，故两者都为 null
        // （Actor 强制"同进同出"，这里天然满足）。
        core.appendWithActor(
            actor = Actor(subject = plugin),
            action = event.action,
            result = event.result,
            detail = event.detail,
        )
    }
}
