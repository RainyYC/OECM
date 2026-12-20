/*
 * OECM — southbound / transport / netconf
 * 把 [HostKeyPolicy] 变成 MINA 的 ServerKeyVerifier
 *
 * ⚠️⚠️ 【为什么"返回 false"不够，必须把原因记下来】
 *    MINA 的 `ServerKeyVerifier.verifyServerKey` 只返回布尔值；返回 false 时
 *    `client.connect(...).verify(...)` 抛出来的是一条笼统的异常，与"连不上/超时/
 *    认证失败"**长得一样**。而运维对这三者的处置完全不同：
 *      - 主机密钥不匹配 → 查带外指纹（可能是中间人！），**不是**去重试
 *      - 超时            → 查网络/端口
 *      - 认证失败        → 查账号/口令
 *    把三者混成一条"连接失败"，等于把最需要警惕的那一种藏了起来。
 *    故本层在拒绝时把（主机、指纹、原因、可直接粘进 known_hosts 的一行）记下来，
 *    由 [SshNetconfChannelFactory] 转成专门的 [NetconfHostKeyException]。
 *
 * ⚠️ 记录用 `compareAndSet(null, ...)`：保留**第一次**拒绝的原因。
 *    后续调用可能因为重连等原因看到不同的失败，但第一次才是根因。
 */
package com.oecm.southbound.transport.netconf

import org.apache.sshd.client.config.hosts.KnownHostEntry
import org.apache.sshd.client.keyverifier.ServerKeyVerifier
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.slf4j.LoggerFactory
import java.net.SocketAddress
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.PublicKey
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** 一次主机密钥拒绝的完整现场（供上层构造"能照着做"的错误信息）。 */
internal data class HostKeyRejection(
    val host: String,
    val port: Int,
    /** 对端实际出示的指纹（OpenSSH 风格，可直接与 `ssh-keygen -lf` 对照）。 */
    val fingerprint: String,
    /** 人可读原因（未知主机 / 密钥变更 / 指纹不在白名单 / 读不到信任库）。 */
    val reason: String,
    /** 可直接粘进 known_hosts 的一行——运维照抄即可，不必自己拼格式。 */
    val knownHostsLine: String,
    /** 该策略下的信任载体（known_hosts 文件路径等），供错误信息指路。 */
    val trustStore: Path?,
    val policyDescription: String,
)

/** 校验器：实现 MINA 的接口，并把"为什么拒绝"留在 [rejection] 里。 */
internal class HostKeyVerifier(
    policy: HostKeyPolicy,
    host: String,
    port: Int,
    warn: (String) -> Unit = HostKeyVerifiers.defaultWarn,
) : ServerKeyVerifier {
    private val delegate = PolicyServerKeyVerifier(policy, host, port, warn) { r -> recordRejection(r) }
    private val rejectionRef = AtomicReference<HostKeyRejection?>(null)

    /**
     * ★★ 「**拒绝发生了**」这个事实的门闩（t77）。
     *
     * ⚠️⚠️ 为什么要它：MINA 在主机密钥被拒时**不会**把会话推进到 `WAIT_AUTH`
     *    （KEX 就中止了）⇒ 等着 `WAIT_AUTH` 的那段等待会**一直等到自己的超时**。
     *    实测（t77 诊断）：拒绝路径 `waitFor(WAIT_AUTH, 30s)` = **恰好 30000ms**，
     *    而"被拒"这件事在 **~1ms** 就已经记在这里了 —— 也就是说那 30 秒是**白等**，
     *    不是在等任何会变的东西。9 条用例因此各白等 30/10 秒（southbound 一个模块
     *    占了全仓测试时间 77%）。
     *    ⇒ 把它做成**可被叫醒的构造**：等待方不再猜状态机，而是等这个门闩。
     */
    private val decisionLatch = java.util.concurrent.CountDownLatch(1)

    /**
     * 等"**校验已作出判断**"（接受或拒绝都算）—— 构造式唤醒的入口。
     *
     * ⚠️ 为什么等这个、而不是等 MINA 的 `WAIT_AUTH`：主机密钥被拒时 MINA **不会**把会话
     *    推进到 `WAIT_AUTH`（KEX 就中止了）⇒ 等它的那段会一直等到超时。而"校验回调跑过了"
     *    才是调用方真正需要的事实（指纹/拒绝现场都在回调里落定）。
     *
     * @return false = 超时（对端一直没出示密钥 ⇒ 环境问题，由调用方报"握手未完成"）
     */
    internal fun awaitDecision(timeoutMillis: Long): Boolean =
        decisionLatch.await(timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS)

    /**
     * 对端**实际出示**的指纹（第一次为准）。
     *
     * ⚠️ 与 [rejection] 的区别：拒绝现场只在"拒了"的时候有，而**取指纹**入口要的是
     *    "对端出示了什么"——**哪怕策略接受了它**（甚至哪怕它没被接受）。
     *    没有这一个字段，"只做 KEX 不认证"那条路就只能靠解析异常反推指纹，
     *    而那正是把"取指纹"绑死在"必须失败"上的写法。
     */
    private val presentedRef = AtomicReference<String?>(null)

    val policy: HostKeyPolicy = policy

    /** 本次连接是否因主机密钥被拒绝；null = 没被拒绝过。 */
    fun rejection(): HostKeyRejection? = rejectionRef.get()

    internal fun recordRejection(r: HostKeyRejection) {
        rejectionRef.compareAndSet(null, r) // 保留第一次（那次才是根因）
    }

    /** 对端出示的指纹；null = 还没走到密钥交换。 */
    fun presentedFingerprint(): String? = presentedRef.get()

    override fun verifyServerKey(
        sshClientSession: ClientSession?,
        remoteAddress: SocketAddress?,
        serverKey: PublicKey?,
    ): Boolean {
        if (serverKey != null) {
            // 先记再判：无论策略接受还是拒绝，这里都留下了"对端出示了什么"。
            presentedRef.compareAndSet(null, HostKeyFingerprint.of(serverKey))
        }
        val accepted = delegate.verifyServerKey(sshClientSession, remoteAddress, serverKey)
        // ★★ 无论接受还是拒绝，都**叫醒等待方**（t77）：
        //    这一行是"把等待换成构造"的落点 —— 等待方等的是"校验已判定"这个**事实**，
        //    不是 MINA 的状态机（主机密钥被拒时它不迁移，于是等待方会白等满超时）。
        //    ⚠️ 顺序：**先把现场记下来（上面 delegate 里已记），再叫醒** ——
        //       被叫醒的人会立刻读 [rejection]/[presentedFingerprint]，反过来会读到 null。
        decisionLatch.countDown()
        return accepted
    }
}

internal object HostKeyVerifiers {
    private val log = LoggerFactory.getLogger("com.oecm.southbound.transport.netconf.hostkey")

    /** 默认告警出口：slf4j（生产走日志框架，脱敏也在那一层）。 */
    val defaultWarn: (String) -> Unit = { msg -> log.warn(msg) }

    /**
     * 为 [policy] 造一个校验器。
     *
     * @param host 配置里的主机名（**不是**反解出来的地址）：known_hosts 里写的是运维填的那个名字
     * @param port 端口（非 22 时按 OpenSSH 约定用 `[host]:port` 匹配）
     * @param warn 告警出口，可注入以便测试断言逃生口确实告警
     */
    fun create(
        policy: HostKeyPolicy,
        host: String,
        port: Int,
        warn: (String) -> Unit = defaultWarn,
    ): HostKeyVerifier {
        val verifier = HostKeyVerifier(policy, host, port, warn)
        // 逃生口在**建立校验器时**就告警一次：不要等到第一条报文发出去才提醒。
        if (policy is HostKeyPolicy.InsecureAcceptAnyHostKey) {
            warn(
                "⚠️ 主机密钥校验已关闭（HostKeyPolicy.InsecureAcceptAnyHostKey）：对端身份未校验，" +
                    "中间人可冒充设备并取得凭据。仅限开发/测试。目标=$host:$port",
            )
        }
        return verifier
    }
}

/**
 * 按策略校验对端公钥。
 *
 * 每个分支的失败都必须**记现场**（见文件头）：只返回 false 会让上层丢掉"为什么"。
 */
private class PolicyServerKeyVerifier(
    private val policy: HostKeyPolicy,
    private val host: String,
    private val port: Int,
    private val warn: (String) -> Unit,
    /** 拒绝现场的出口：由 HostKeyVerifier 注入（它负责保留第一次的原因）。 */
    private val onReject: (HostKeyRejection) -> Unit,
) : ServerKeyVerifier {
    /** 逃生口的告警只打一次：连一次打一条是有用的提醒，连 N 次刷屏会让人关掉日志。 */
    private val insecureWarned = AtomicBoolean(false)

    override fun verifyServerKey(
        sshClientSession: ClientSession?,
        remoteAddress: SocketAddress?,
        serverKey: PublicKey?,
    ): Boolean {
        if (serverKey == null) {
            onReject(rejection("对端未提供主机公钥", "-", null, "?"))
            return false
        }
        val fingerprint = HostKeyFingerprint.of(serverKey)
        val pasteReady = HostKeyFingerprint.knownHostsLine(host, port, serverKey)
        val presentedBase64 =
            PublicKeyEntry
                .toString(serverKey)
                .trim()
                .split(Regex("\\s+"))
                .getOrNull(1)

        return when (policy) {
            is HostKeyPolicy.KnownHosts ->
                verifyAgainstStore(policy.path, fingerprint, presentedBase64, pasteReady, allowFirstUse = false)

            is HostKeyPolicy.TrustOnFirstUse ->
                verifyAgainstStore(policy.path, fingerprint, presentedBase64, pasteReady, allowFirstUse = true)

            is HostKeyPolicy.Fingerprints ->
                if (HostKeyFingerprint.matchesAny(fingerprint, policy.allowed)) {
                    true
                } else {
                    reject(
                        "对端指纹不在白名单内（白名单 ${policy.allowed.size} 个）",
                        fingerprint,
                        pasteReady,
                        null,
                    )
                }

            HostKeyPolicy.InsecureAcceptAnyHostKey -> {
                if (insecureWarned.compareAndSet(false, true)) {
                    warn(
                        "⚠️ 主机密钥校验已关闭（HostKeyPolicy.InsecureAcceptAnyHostKey）：" +
                            "对端身份未校验，中间人可冒充设备并取得凭据。" +
                            "仅限开发/测试；生产请改用 HostKeyPolicy.KnownHosts / " +
                            "TrustOnFirstUse / Fingerprints。目标=$host:$port，对端指纹=$fingerprint",
                    )
                }
                true
            }
        }
    }

    /**
     * known_hosts / TOFU 共用的匹配逻辑。
     *
     * @param allowFirstUse true = TOFU：未见过的密钥**持久化**后放行；false = 严格：拒绝
     */
    private fun verifyAgainstStore(
        path: Path,
        fingerprint: String,
        presentedBase64: String?,
        pasteReady: String,
        allowFirstUse: Boolean,
    ): Boolean =
        // ⚠️⚠️ **读 → 判 → 写**三件事必须在同一临界区内完成。
        //    原来的锁只包住 append：两个并发首次连接会**各自**看到空文件，
        //    然后把**两个不同的主机密钥**都追加进去；此后"匹配任意一条即放行"，
        //    TOFU 就退化成了多密钥白名单（2026-11-02 审计发现，这是安全等级的问题）。
        //    ⚠️ 这只覆盖**同一 JVM**；多进程同时首连仍可能各写一条——
        //       跨进程需要文件锁（`FileChannel.lock`），当前部署形态（单进程）下未做，
        //       已记录为已知边界。
        synchronized(PERSIST_LOCK) {
            verifyAgainstStoreLocked(path, fingerprint, presentedBase64, pasteReady, allowFirstUse)
        }

    private fun verifyAgainstStoreLocked(
        path: Path,
        fingerprint: String,
        presentedBase64: String?,
        pasteReady: String,
        allowFirstUse: Boolean,
    ): Boolean {
        // ⚠️ 【"文件不存在" ≠ "读不到"】
        //    前者是正常状态：known_hosts 首次使用时本来就不存在；TOFU 的首个设备也是。
        //    把它当成读取失败会让 TOFU **永远无法首次信任**（真踩过：三个 TOFU 用例同时红）。
        //    而"文件存在但读失败"（权限、损坏、路径是目录）才是必须 fail-closed 的情形。
        val entries =
            if (!Files.exists(path)) {
                emptyList()
            } else {
                try {
                    KnownHostEntry.readKnownHostEntries(path)
                } catch (e: Exception) {
                    // ⚠️ 读不到信任库 = 无法校验 = **拒绝**（fail-closed）。
                    //    若这里放行，"把 known_hosts 改成不可读"就成了绕过校验的捷径。
                    return reject(
                        "无法读取信任库 $path（${e.javaClass.simpleName}: ${e.message}）",
                        fingerprint,
                        pasteReady,
                        path,
                    )
                }
            }
        val matching = entries.filter { runCatching { it.isHostMatch(host, port) }.getOrDefault(false) }
        if (matching.isEmpty()) {
            if (!allowFirstUse) {
                val why =
                    if (!Files.exists(path)) {
                        "信任库文件尚不存在（$path）"
                    } else {
                        "信任库里没有 $host:$port 的条目"
                    }
                return reject(
                    "$why —— 未知主机一律拒绝（fail-closed）。首次纳管请按下面的行登记，" +
                        "或改用 HostKeyPolicy.TrustOnFirstUse",
                    fingerprint,
                    pasteReady,
                    path,
                )
            }
            // TOFU：先落盘再放行。顺序不能反——先放行后落盘的话，落盘失败就成了"静默不校验"。
            return try {
                persistTrust(path, pasteReady)
                true
            } catch (e: Exception) {
                reject("首次信任写入失败（$path）：${e.message}——拒绝本次连接（宁可不连，也不静默信任）", fingerprint, pasteReady, path)
            }
        }
        val expected = matching.mapNotNull { HostKeyFingerprint.base64Of(it.keyEntry) }
        if (presentedBase64 != null && expected.any { it == presentedBase64 }) return true
        return reject(
            "主机密钥与信任库中的记录不一致（可能是中间人攻击，也可能是设备重装/换密钥）。" +
                "若确认是后者，请删除旧条目后重新纳管",
            fingerprint,
            pasteReady,
            path,
        )
    }

    /**
     * 持久化首次信任。
     *
     * ⚠️ 必须 `force(true)`：只 write 不 fsync 的话内容可能还在内核页缓存里，
     *    机器一崩就丢了——下一次连接会把"已知主机"重新当"未知主机"信任，
     *    于是 TOFU 退化成"每次都信任新密钥"（本任务点名要防的假安全）。
     */
    private fun persistTrust(
        path: Path,
        line: String,
    ) {
        val absolute = path.toAbsolutePath()
        absolute.parent?.let { Files.createDirectories(it) }
        val existed = Files.exists(absolute)
        synchronized(PERSIST_LOCK) {
            Files.write(
                absolute,
                (line + "\n").toByteArray(Charsets.UTF_8),
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND,
            )
            FileChannel.open(absolute, StandardOpenOption.WRITE).use { it.force(true) }
        }
        if (!existed) {
            // 信任库是"写错就失效"的文件：新建时尽量收紧权限（非 POSIX 文件系统会失败，忽略）。
            runCatching {
                Files.setPosixFilePermissions(absolute, PosixFilePermissions.fromString("rw-------"))
            }
        }
    }

    private fun reject(
        reason: String,
        fingerprint: String,
        pasteReady: String,
        trustStore: Path?,
    ): Boolean {
        onReject(rejection(reason, fingerprint, trustStore, pasteReady))
        return false
    }

    private fun rejection(
        reason: String,
        fingerprint: String,
        trustStore: Path?,
        pasteReady: String,
    ) = HostKeyRejection(
        host = host,
        port = port,
        fingerprint = fingerprint,
        reason = reason,
        knownHostsLine = pasteReady,
        trustStore = trustStore,
        policyDescription = policy.describe(),
    )

    private companion object {
        /** 多线程/多进程同时写信任库时的进程内串行化（跨进程由 O_APPEND 的行原子性兜底）。 */
        val PERSIST_LOCK = Any()
    }
}
