/*
 * OECM — southbound / transport / netconf
 * 主机密钥校验策略（对端身份校验）
 *
 * ⚠️⚠️ 【为什么必须有这一层】
 *    在补上它之前，本传输层用的是 MINA 的 `AcceptAllServerKeyVerifier`——即**不校验**
 *    对端公钥。这意味着任何能劫持路由的人都可以冒充设备：我们仍然会**把口令交给它**。
 *    而 §9.2（最小权限账号）限制的是"认证通过后能做什么"，§9.7（纳管白名单）限制的是
 *    "连哪些地址"——**两者都拦不住中间人**。故这不是"锦上添花的加固"，是凭据防线的一部分。
 *
 * ⚠️⚠️ 【默认必须是 fail-closed】
 *    [DEFAULT] 是 [KnownHosts]（严格：未知或变更一律拒绝），与 OpenSSH 的默认姿态一致。
 *    刻意**不**把 [TrustOnFirstUse] 设为默认：TOFU 的**第一次**连接是明文信任的，
 *    把"第一次不受保护"设为全局默认，等于"看起来像校验了"——正是本任务要防的假安全。
 *    TOFU 是可用的选项，但要由运维显式选择（并知道首次连接的风险窗口）。
 *
 * ⚠️ 【逃生口必须"名字就写着不安全"】
 *    [InsecureAcceptAnyHostKey] 是显式逃生口，名字里带 `Insecure`，
 *    启用时**每条连接都会 WARN**（见 HostKeyVerifiers）。命名与告警是两道提醒，
 *    缺一不可：只靠文档里的警告，在代码里是看不见的。
 */
package com.oecm.southbound.transport.netconf

import org.apache.sshd.client.config.hosts.KnownHostEntry
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntry
import java.nio.file.Path
import java.security.PublicKey
import java.util.Base64

/**
 * 对端主机密钥的校验策略。
 *
 * 选择哪一个，本质是在回答"**第一次见到这台设备时，凭什么信它**"：
 *  - [KnownHosts]：凭什么信？——运维**事先**把密钥放进了文件（有带外信任渠道）。最严格。
 *  - [Fingerprints]：同上，但信任载体是"指纹"（运维从设备控制台/交付单拿到）。
 *  - [TrustOnFirstUse]：凭什么信？——**第一次不信也得信**，但此后锁定。有风险窗口。
 *  - [InsecureAcceptAnyHostKey]：不回答这个问题（等价于不校验）。仅开发/测试。
 */
sealed interface HostKeyPolicy {
    /**
     * 用 known_hosts 文件校验（严格）。
     *
     * 行为（与 OpenSSH 一致）：
     *  - 文件里**没有**该主机的条目 → 拒绝（未知主机）
     *  - 有条目但密钥**不同** → 拒绝（密钥变更，可能是中间人或设备重装）
     *  - 条目匹配 → 通过
     *
     * 文件里的 hashed 条目（`|1|salt|hash`）由 MINA 的解析器处理，本层不自己解析格式。
     */
    data class KnownHosts(
        val path: Path,
    ) : HostKeyPolicy {
        init {
            require(path.toString().isNotBlank()) { "known_hosts 路径不得为空" }
        }

        override fun describe(): String = "KnownHosts(${path.fileName})"
    }

    /**
     * 首次信任并**持久化**到 [path]。
     *
     * ⚠️⚠️ 【必须持久化，否则就是假安全】
     *    不落盘的 TOFU 等于"每次连接都信任当时看到的那个密钥"——它与
     *    [InsecureAcceptAnyHostKey] 的实际防护力相同，却**看起来像校验过**。
     *    这正是本任务点名要防的形态，故本实现：
     *      1. 首次见到某主机时，把密钥**写入文件并 fsync**，然后才放行；
     *      2. 之后每次连接都按文件校验，密钥变更一律拒绝。
     *    两条都有断言钉住（HostKeyVerificationTest）。
     *
     * @param path 信任库路径。建议放在只有运维可写的位置（本实现新建时设为 0600）。
     */
    data class TrustOnFirstUse(
        val path: Path,
    ) : HostKeyPolicy {
        init {
            require(path.toString().isNotBlank()) { "TOFU 信任库路径不得为空" }
        }

        override fun describe(): String = "TrustOnFirstUse(${path.fileName})"
    }

    /**
     * 指纹白名单（`SHA256:...`，与 `ssh-keygen -lf` 的输出同格式）。
     *
     * ⚠️ 空集合是**拒绝一切**而不是"接受一切"：集合为空多半是配置漏了，
     *    此时必须 fail-closed。这一点由 `init` 里拒绝空集合进一步强化（早失败、错得明显）。
     */
    data class Fingerprints(
        val allowed: Set<String>,
    ) : HostKeyPolicy {
        init {
            require(allowed.isNotEmpty()) {
                "指纹白名单为空 = 谁都连不上（fail-closed）。若确实不想校验，请显式用 " +
                    "HostKeyPolicy.InsecureAcceptAnyHostKey（名字里就写着不安全）"
            }
        }

        override fun describe(): String = "Fingerprints(${allowed.size} 个)"
    }

    /**
     * ⚠️⚠️ 逃生口：**不校验**对端主机密钥。仅限开发/测试。
     *
     * 名字里带 `Insecure` 是刻意的：让它在代码审查与配置文件里**一眼可见**，
     * 而不是伪装成一个看起来中性的选项。启用后每条连接都会打 WARN。
     */
    object InsecureAcceptAnyHostKey : HostKeyPolicy {
        override fun describe(): String = "InsecureAcceptAnyHostKey(⚠️ 不校验对端身份)"
    }

    /** 供日志/`toString` 使用的**不含敏感路径细节**的简述。 */
    fun describe(): String

    companion object {
        /**
         * 覆盖默认 known_hosts 路径的系统属性。
         *
         * ⚠️ 存在的理由：默认路径在 `$HOME` 下，而测试（与容器化部署）不能依赖 `$HOME`。
         *    没有它就只能让测试去写用户的 `~/.ssh/known_hosts`——那会污染开发机。
         */
        const val KNOWN_HOSTS_PROPERTY: String = "oecm.hostKey.knownHosts"

        /**
         * **默认策略：严格的 known_hosts 校验（fail-closed）。**
         *
         * ⚠️ 这是本层最重要的一个默认值：默认**会**校验对端身份。
         *    未配置 known_hosts 条目的设备连不上——这是期望行为，不是故障。
         *
         * 用 `get()` 而不是 `val`：属性可被测试/运维在运行期设置，缓存住会读到旧值。
         */
        val DEFAULT: HostKeyPolicy
            get() = KnownHosts(defaultKnownHostsPath())

        /**
         * 默认 known_hosts 路径：`-Doecm.hostKey.knownHosts=...` 优先，否则 `~/.ssh/known_hosts`。
         */
        fun defaultKnownHostsPath(): Path {
            System.getProperty(KNOWN_HOSTS_PROPERTY)?.takeIf { it.isNotBlank() }?.let { return Path.of(it) }
            // MINA 的默认值就是 ~/.ssh/known_hosts；用它而不是自己拼 $HOME，避免两套规则。
            return KnownHostEntry.getDefaultKnownHostsFile()
        }
    }
}

/**
 * 主机密钥指纹工具。
 *
 * ⚠️ 指纹格式与 OpenSSH **完全一致**：对 SSH wire 格式的公钥 blob 做 SHA-256，
 *    再 base64（去 padding），前缀 `SHA256:`。这样运维可以直接拿
 *    `ssh-keygen -lf` 的输出与我们的错误信息/白名单对照——格式不一致会让
 *    "看起来配对了"变成一句空话（真正的对手是混淆，不是攻击者）。
 *    这条一致性有实测断言钉住（用一个真密钥 + `ssh-keygen` 的输出做 fixture）。
 */
object HostKeyFingerprint {
    /** 计算 OpenSSH 风格的指纹（`SHA256:...`）。 */
    fun of(key: PublicKey): String = KeyUtils.getFingerPrint(key)

    /**
     * 宽松比较：忽略大小写、忽略 `SHA256:` 前缀、忽略 base64 的 `=` 填充。
     *
     * ⚠️ 之所以宽松：运维从不同渠道抄来的指纹常常带不带前缀、带不带 padding 各不相同。
     *    这里宽松的**只是书写形式**，"是否在集合里"的判定依然严格。
     */
    fun normalize(raw: String): String {
        var s = raw.trim()
        if (s.startsWith("SHA256:", ignoreCase = true)) s = s.substring("SHA256:".length)
        s = s.trim().trimEnd('=')
        return s.replace(" ", "")
    }

    /** 白名单里是否有与 [actual] 相等的指纹。 */
    fun matchesAny(
        actual: String,
        allowed: Set<String>,
    ): Boolean {
        val a = normalize(actual)
        return allowed.any { normalize(it) == a }
    }

    /**
     * 这串文本是不是一份**形状正确**的 SHA-256 指纹（`SHA256:` 前缀与 base64 padding 可有可无）。
     *
     * ★ 判据与 [normalize]/[matchesAny] **同一条规范化规则**：先按它们的方式规范化，
     *   再看规范化结果能否解出 **32 字节**（SHA-256 的输出长度；`ssh-keygen -lf` 的指纹恰好如此）。
     *   ⇒ 录入校验与连接时比对用的是同一套"指纹长什么样"的知识，不另写一套正则。
     *
     * ⚠️ 它只判**形状**，不判"这是不是对端那把钥匙" —— 后者只能靠 probe/confirm 的比对。
     * ⚠️ 必须用**标准** base64 解码器：OpenSSH 指纹用标准字母表（可能含 `+`/`/`），不是 base64url。
     */
    fun isValid(raw: String): Boolean {
        val normalized = normalize(raw)
        if (normalized.isEmpty()) return false
        return try {
            Base64.getDecoder().decode(normalized).size == SHA256_BYTES
        } catch (_: IllegalArgumentException) {
            // 不是合法 base64（或含 URL-safe 字母表）⇒ 形状不合法，**不抛**。
            false
        }
    }

    /** SHA-256 的输出字节数（规范化后的指纹 base64 解码应得这么多字节）。 */
    private const val SHA256_BYTES: Int = 32

    /**
     * 生成**可直接粘进 known_hosts**的一行（运维按错误信息照抄即可）。
     *
     * ⚠️ 端口非 22 时必须用 `[host]:port` 形式（OpenSSH 约定），
     *    NETCONF 用的是 830——写错的后果是"明明加了条目却还是拒绝"，非常难查。
     */
    fun knownHostsLine(
        host: String,
        port: Int,
        key: PublicKey,
    ): String {
        val hostPattern = if (port == 22) host else "[$host]:$port"
        return "$hostPattern ${PublicKeyEntry.toString(key)}"
    }

    /** 从一条 known_hosts/key 行里取出 base64 公钥体（用于比较密钥是否相同）。 */
    internal fun base64Of(entry: Any): String? =
        when (entry) {
            is org.apache.sshd.common.config.keys.AuthorizedKeyEntry ->
                entry
                    .toString()
                    .trim()
                    .split(Regex("\\s+"))
                    .getOrNull(1)
            else -> null
        }

    /** 供测试构造假指纹（**不是**任何真实密钥的指纹）。 */
    internal fun dummy(seed: String): String =
        "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(seed.toByteArray(Charsets.UTF_8))
}
