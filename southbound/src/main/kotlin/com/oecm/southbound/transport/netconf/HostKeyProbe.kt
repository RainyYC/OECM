/*
 * OECM — southbound / transport / netconf
 * 「只做 KEX、不认证」的取指纹入口（t72 的 P2）
 *
 * ============================================================================
 * 【它解决的是"顺序"问题，而不是"少校验一次"】
 *
 *   界面上加设备时，有一步是**人工核对对端指纹**。而在此之前，southbound 只有
 *   "连上并认证"这一个入口 ⇒ 想拿指纹就得**先把凭据交出去**。
 *   于是要么凭据先给了不该给的对方，要么运维跳过核对。
 *
 *   现在：**只做密钥交换（KEX）、不认证** → 拿到指纹给人核对 → 确认后才填凭据。
 *   ★ 这在协议上本来就是**对的顺序**：SSH 的 KEX 在认证之前。
 *
 * ============================================================================
 * 【★★ 它不是一个"跳过校验"的口子 —— 它**就是**校验那一步】
 *
 *   · 本文件的入参类型 [HostKeyProbeRequest] **没有 username / password 字段**
 *     —— 不是"我们不发送"，而是**这里根本没有可发送的东西**（结构使然）。
 *   · 对端身份仍然按 [HostKeyPolicy] 校验，用的是与生产那条路**同一个**
 *     `HostKeyVerifiers.create(...)`（见 [SshHandshake] 的文件头）；
 *   · ⚠️ 本入口**不新增任何**"不校验 / 接受任意"开关。
 *     既有的逃生口只有 [HostKeyPolicy.InsecureAcceptAnyHostKey]（老代码就有，
 *     且启用即告警）；本入口只是**沿用**策略，不提供新的绕过方式。
 *   · §9.2 的原话仍然成立：**不会退回"不校验对端"**。
 *
 * ============================================================================
 * 【失败语义：与既有那条路同口径】
 *
 *   · 连不上 / KEX 失败 ⇒ [NetconfConnectException]（**明确失败**，不是 null、不静默）；
 *   · 对端身份**被策略拒绝**（未知主机 / 密钥变更 / 不在白名单）⇒ **不抛异常**：
 *     返回的 [HostKeyPresentation.trusted] = false 并带上原因与"可直接粘贴的一行"。
 *     ★ 理由：**"取指纹"这个动作本身不该因为"不符"而失败** ——
 *       不符是给**人**看的判断（他正要决定要不要信任这把新密钥），
 *       把它变成异常等于让工具替人下结论。
 *   · ⚠️ 反过来，用凭据那条路（`NetconfSshTransport`）在同样情形下**必须**抛
 *     [NetconfHostKeyException]（身份可疑时绝不能继续把口令递过去）——
 *     两条路的差别正是本笔存在的意义。
 * ============================================================================
 */
package com.oecm.southbound.transport.netconf

import java.nio.file.Path

/**
 * 取指纹的请求。**刻意不含任何凭据字段**（见文件头）。
 *
 * @param host 配置里的主机名（不是反解出来的地址）：known_hosts 里写的是运维填的那个名字。
 * @param port SSH 端口（非 22 时按 OpenSSH 约定用 `[host]:port` 匹配 known_hosts）。
 * @param connectTimeoutMillis 建连与 KEX 的超时。
 * @param hostKeyPolicy 校验策略。⚠️ **必填且无"不校验"默认值**：本入口不提供新逃生口。
 */
data class HostKeyProbeRequest(
    val host: String,
    val port: Int = NetconfConnectConfig.DEFAULT_PORT,
    val connectTimeoutMillis: Long = 10_000,
    val hostKeyPolicy: HostKeyPolicy,
) {
    init {
        require(host.isNotBlank()) { "host 不得为空" }
        require(port in 1..65535) { "port 非法：$port" }
        require(connectTimeoutMillis > 0) { "connectTimeoutMillis 必须为正：$connectTimeoutMillis" }
    }

    /**
     * ⚠️ 与 [NetconfConnectConfig] 一样遮蔽敏感项：这里没有凭据，
     *    但策略可能含**信任库路径**（会泄露账号名与目录布局）⇒ 只打印简写。
     */
    override fun toString(): String =
        "HostKeyProbeRequest(host=$host, port=$port, connectTimeoutMillis=$connectTimeoutMillis, " +
            "hostKeyPolicy=${hostKeyPolicy.describe()})"
}

/**
 * 对端出示的主机密钥（取值都是"给人核对/照抄"用的）。
 *
 * @param fingerprint OpenSSH 风格指纹（`SHA256:…`），与 `ssh-keygen -lf` 同一算法。
 * @param trusted 这份密钥是否被 [HostKeyProbeRequest.hostKeyPolicy] 接受。
 *        ★ 注意：`false` **不是错误** —— 它正是"核对"这一步的输入。
 * @param reason `trusted=false` 时的人可读原因（未知主机 / 密钥变更 / 不在白名单 / 读不到信任库）。
 * @param knownHostsLine 可直接粘进 known_hosts 的一行；**策略接受时为 null**（没有要贴的东西）。
 * @param trustStore 该策略下的信任载体（known_hosts 路径等），供界面指路。
 */
data class HostKeyPresentation(
    val host: String,
    val port: Int,
    val fingerprint: String,
    val trusted: Boolean,
    val reason: String?,
    val knownHostsLine: String?,
    val trustStore: Path?,
    val policyDescription: String,
)

/**
 * 「先看指纹、再输密码」那一步的实现：连上 → 完成 KEX → **拿指纹** → 断开。
 *
 * ⚠️ 本对象**不建客户端、不做校验**：那些由 [SshHandshake] 提供（**唯一**一份实现）。
 *    它只负责"走到 KEX 完成为止，然后取指纹走人"。
 */
object HostKeyProbe {
    /**
     * 只做 KEX、**不认证**，返回对端出示的主机密钥。
     *
     * @param warn 告警出口（逃生口 [HostKeyPolicy.InsecureAcceptAnyHostKey] 启用时必须告警）。
     * @throws NetconfConnectException 连不上 / KEX 失败（**明确失败**）。
     *         ⚠️ 对端身份"不符"**不**抛异常 —— 见 [HostKeyPresentation.trusted]。
     */
    fun probe(
        request: HostKeyProbeRequest,
        warn: (String) -> Unit = HostKeyVerifiers.defaultWarn,
    ): HostKeyPresentation {
        val (client, verifier) =
            SshHandshake.startClient(
                host = request.host,
                port = request.port,
                policy = request.hostKeyPolicy,
                warn = warn,
            )
        try {
            // ★ 只到 KEX 为止：**不** addPasswordIdentity、**不** auth()。
            //   ⚠️ 这里传的是常量占位用户名（MINA 的会话对象需要一个 user 字段），
            //      它**不出现在任何报文里**：SSH 的用户名是在 userauth 请求中传的，
            //      而 KEX 报文里没有它。"零次认证尝试"由用例在**线缆层**断言。
            SshHandshake.handshake(
                client = client,
                verifier = verifier,
                host = request.host,
                port = request.port,
                timeoutMillis = request.connectTimeoutMillis,
                userPlaceholder = KEX_ONLY_PLACEHOLDER_USER,
            )

            // 到这一步：密钥交换完成、对端身份已按策略校验过（接受或拒绝都已落定）。
            val fingerprint =
                verifier.presentedFingerprint()
                    ?: throw NetconfConnectException(
                        "KEX 已完成但拿不到对端指纹（$request）：这不是「连不上」，" +
                            "而是校验器没被调用 —— 属于实现缺陷，请报 bug",
                    )
            val rejection = verifier.rejection()
            return HostKeyPresentation(
                host = request.host,
                port = request.port,
                fingerprint = fingerprint,
                trusted = rejection == null,
                reason = rejection?.reason,
                knownHostsLine = rejection?.knownHostsLine,
                trustStore = rejection?.trustStore,
                policyDescription = request.hostKeyPolicy.describe(),
            )
        } catch (t: Throwable) {
            // 连不上 / KEX 失败 ⇒ 明确失败；身份被拒 ⇒ 专门异常（由 SshHandshake 翻译）。
            SshHandshake.translateOrRethrow(t, verifier, request.host, request.port)
        } finally {
            // ⚠️ 无论成败都断开：本入口**不留会话**（它只取一次指纹）。
            runCatching { client.stop() }
        }
    }

    /**
     * 占位用户名：**只是一段不会离开本进程的字符串**。
     *
     * ⚠️ 刻意不是 `""`：MINA 对空 user 的会话行为未定义（且日志里会出现空字段）。
     *    同时也刻意**不是**配置里的真实用户名 —— 本入口拿不到它（类型里就没有）。
     */
    internal const val KEX_ONLY_PLACEHOLDER_USER: String = "oecm-kex-probe"
}
