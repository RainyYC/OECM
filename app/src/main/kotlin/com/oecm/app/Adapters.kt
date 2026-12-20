/*
 * OECM — app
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
 *   southbound     ──提供──▶ NetconfTransport（真实传输层，由 app 按凭据与信任锚建出来）
 *                            → 交给 **session 模块自己的** NetconfSession 适配器（t14 归位）
 *
 * ⚠️ 【这份清单在缩短，而不是变长——这是判断归位是否正确的标志】
 *    原先把三类适配都放在装配层的理由各不相同，逐条复核后：
 *      · "NetconfTransport → NetconfSession" ——**理由不成立**（session 已依赖 southbound），
 *        已归位到 `com.oecm.session.TransportNetconfSession`：适配器与它的端口
 *        （NetconfSession 接口）现在同处一个模块，第二个消费 session 的地方不必再抄一遍；
 *      · "SessionProvider"（缺 pluginId）与 "WriteAuditSink" —— 仍需要装配层转接，
 *        原因见各自的 KDoc（属真正的跨模块接缝：兄弟模块不得互相依赖）。
 *    ⚠️ 归位**不改变依赖方向**：没有新增任何模块依赖边。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.audit.Actor
import com.oecm.host.audit.CoreAuditSink
import com.oecm.host.audit.Subject
import com.oecm.host.security.CredentialStore
import com.oecm.host.security.DeviceCredential
import com.oecm.plugin.ManagedSession
import com.oecm.plugin.loader.SessionProvider
import com.oecm.session.ManagedSessionFactory
import com.oecm.session.NetconfSession
import com.oecm.session.SessionFactory
import com.oecm.session.TransportNetconfSession
import com.oecm.session.WriteAuditRecord
import com.oecm.session.WriteAuditSink
import com.oecm.session.WriteSubject
import com.oecm.southbound.model.DeviceRef
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import com.oecm.southbound.transport.netconf.NetconfConnectConfig
import com.oecm.southbound.transport.netconf.NetconfSshTransport
import java.time.Clock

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
        val cred =
            credentialProvider?.invoke(device)
                ?: CredentialStore.fromEnvironment(device.opaqueId) { env[it] }
                ?: throw ConfigException(
                    "设备 ${device.opaqueId} 没有凭据：§9.2 要求凭据经环境变量或凭据库注入，不得落在配置文件里。" +
                        "环境变量命名约定见 CredentialStore.fromEnvironment " +
                        "（OECM_DEVICE_<HOST>_USERNAME / _PASSWORD，HOST 中的 . : - 换成下划线并大写）。" +
                        "注意：命名约定本身是 host 模块的待确认项（见其 KDoc），若运维已有约定需先对齐。",
                )
        val chars = cred.password.revealForSessionUse()
        val plain =
            try {
                String(chars)
            } finally {
                chars.fill('\u0000')
            }
        val policy =
            hostKeyPolicy ?: throw ConfigException(
                "设备 ${device.opaqueId} 无法建连：对端主机密钥的信任锚未配置。" +
                    "必须显式给出一个（三者互斥）：" +
                    "${ConfigKeys.HOSTKEY_KNOWN_HOSTS}=<known_hosts 路径>（推荐，与 OpenSSH 一致）、" +
                    "${ConfigKeys.HOSTKEY_FINGERPRINTS}=SHA256:...（多个用逗号分隔）、" +
                    "${ConfigKeys.HOSTKEY_TOFU}=<TOFU 信任库路径>（首次信任并落盘，适合首次纳管）。" +
                    "⚠️ 不会退回'不校验对端'：§9.2 的最小权限账号与 §9.7 的纳管白名单" +
                    "都拦不住中间人——把口令交给谁，只能靠这项校验回答。" +
                    "若这是开发/演示环境，请显式使用 HostKeyPolicy.InsecureAcceptAnyHostKey" +
                    "（名字里就写着不安全，且每条连接都会打 WARN）。",
            )
        val transport =
            NetconfSshTransport(
                NetconfConnectConfig(
                    host = device.opaqueId,
                    port = port,
                    username = cred.username,
                    password = plain,
                    hostKeyPolicy = policy,
                ),
            )
        // 会话适配器归位在 session 模块（t14）；app 这一半只负责凭据与对端信任锚（§9.2 / §9.7）——那两件事只有装配层知道。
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
internal class CoreSessionProvider(
    private val sessions: ManagedSessionFactory,
) : SessionProvider {
    override suspend fun acquire(
        dev: DeviceRef,
        purpose: String,
    ): ManagedSession = sessions.acquire(CORE_LEASE_OWNER, dev, purpose)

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
internal class AuditWriteSink(
    private val core: CoreAuditSink,
) : WriteAuditSink {
    override fun record(record: WriteAuditRecord) {
        val messageId = record.messageIds.singleOrNull()
        val actor =
            Actor(
                subject = subjectOf(record.subject),
                // Actor 强制"会话与 message-id 同进同出"：只有一个 message-id 时才有可对齐的通道。
                sessionId = if (messageId != null) record.sessionId else null,
                rpcMessageId = messageId?.toString(),
            )
        core.appendWithActor(
            actor = actor,
            action = record.action,
            result = record.result,
            detail =
                record.detail +
                    buildMap {
                        put("device", record.device.opaqueId)
                        put("sessionId", record.sessionId)
                        put("subject", record.subject.describe())
                        if (record.messageIds.isNotEmpty()) {
                            put("messageIds", record.messageIds.joinToString(","))
                        }
                    },
        )
    }

    private fun subjectOf(subject: WriteSubject): Subject =
        when (subject) {
            is WriteSubject.User -> Subject.User(subject.id)
            is WriteSubject.System -> Subject.System(subject.jobId)
            // jobId 直接透传（可空）：null = "本次写不隶属任何作业"，这是**确定的事实**，
            // 不是"不知道"。伪造一个作业名会让审计读者以为存在一个可追的作业。
            is WriteSubject.Plugin -> Subject.Plugin(subject.pluginId, subject.jobId)
        }
}
