/*
 * OECM — southbound / transport / netconf
 * 主机密钥校验策略单测（不起 SSH）
 *
 * ⚠️ 【本文件最重要的两条断言】
 *    1. 指纹与 OpenSSH 的 `ssh-keygen -lf` **完全一致**——否则运维拿着
 *       `ssh-keygen` 的输出对着我们的报错看，会得出"指纹不对，可能被劫持"的错误结论。
 *       故用一个**真实密钥**做 fixture（其指纹由 `ssh-keygen -lf` 实测得到，写在常量里）。
 *    2. TOFU **必须持久化**，且**密钥变更必须拒绝**——这是本任务点名要防的"假安全"：
 *       不落盘的 TOFU 等于每次都信任当时看到的密钥，防护力与"不校验"相同，
 *       却看起来像校验过。
 */
package com.oecm.southbound.transport.netconf

import org.apache.sshd.common.config.keys.AuthorizedKeyEntry
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.PublicKey

class HostKeyVerificationTest {
    private val tempDirs = ArrayList<Path>()

    @AfterEach
    fun cleanup() {
        tempDirs.forEach { d ->
            runCatching {
                Files.walk(d).use { s ->
                    s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
                }
            }
        }
        tempDirs.clear()
    }

    private fun tempDir(): Path = Files.createTempDirectory("oecm-hostkey-test-").also { tempDirs.add(it) }

    // ========================================================================
    // 夹具：一个真实公钥 + 它的 ssh-keygen 指纹
    // ========================================================================

    /** 一台真实主机的公钥（公钥不是秘密；指纹由 `ssh-keygen -lf` 实测得到）。 */
    private val realPublicKeyLine: String =
        "ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABgQCkd7VKysB1e/LwbdovoN2gE+qHdbHqGFXnNRlQNI0t5N8L" +
            "4zaIXLDFgmdDoGxxBNYbks8DRSTbChi1/A5Kf2a/COJTra5WTsLicammlaKcclfbCz4NtzZ9JcqqiiB7QETD" +
            "DEx/US1tULSKBnbvevx2nd4eRzTPUqFvM1gKDMYwzZaO5f7CrhEMc1AQkD7BZeNE6uKyvhXZi+8PJ1Cjlmau" +
            "mUlbfi75cVP8LsySnwj+WffNrjDreW/+Mm3FFkHzqg+eo//bsLzos2U4ww1RbVsAI0ymn48dhUtydSkvXFeC" +
            "UMogh3FU8ouPdzNgrcvxnMdNxgSrh90RZlIyuQ1cKiSQJM/RmdnMi/A5oHRmNgNop2qL8x+AD7OzUSO00xJN" +
            "PhOOCdBfczolkF/oYrBxVoi7BqkAgfzK6oaFSpAJQhkquBdM4ZTOMLLC+bNUJmDLGPCd7QJHiTF5XuZBl6Fw" +
            "VHmAZMtFaxd2oL/nPo0UqsTCyriLybt6Hc3RZPkiTPRGWdM=" +
            " root@rainy-aosc"

    /** `ssh-keygen -l -f <上面那把公钥>` 的实测输出（本机实跑得到）。 */
    private val realPublicKeySshKeygenFingerprint: String =
        "SHA256:zn4Kd9FxBqadAsq382H7OdpK0UKBjYU/YBd+V6PQSfw"

    private fun publicKeyOf(line: String): PublicKey =
        AuthorizedKeyEntry.parseAuthorizedKeyEntry(line).resolvePublicKey(null, PublicKeyEntryResolver.IGNORING)

    private val realPublicKey: PublicKey get() = publicKeyOf(realPublicKeyLine)

    /** 造一把**不同**的密钥（用于"密钥变更"用例）。 */
    private fun anotherPublicKey(): PublicKey =
        KeyPairGenerator
            .getInstance("RSA")
            .apply { initialize(2048) }
            .generateKeyPair()
            .public

    private fun verifierFor(
        policy: HostKeyPolicy,
        host: String = "127.0.0.1",
        port: Int = 830,
    ): Pair<HostKeyVerifier, MutableList<String>> {
        val warnings = ArrayList<String>()
        val v = HostKeyVerifiers.create(policy, host, port) { msg -> warnings.add(msg) }
        return v to warnings
    }

    // ========================================================================
    // 1. 指纹格式：必须与 ssh-keygen 一致
    // ========================================================================

    @Test
    fun `指纹与 OpenSSH 的 ssh-keygen 输出完全一致`() {
        val actual = HostKeyFingerprint.of(realPublicKey)
        assertEquals(
            realPublicKeySshKeygenFingerprint,
            actual,
            "指纹格式必须与 `ssh-keygen -lf` 一致：运维要拿它对照设备控制台/交付单，" +
                "格式不同会把『指纹不对』误报成安全问题",
        )
    }

    @Test
    fun `指纹比较忽略前缀大小写与 base64 填充`() {
        val fp = realPublicKeySshKeygenFingerprint
        val bare = fp.removePrefix("SHA256:")
        assertTrue(HostKeyFingerprint.matchesAny(fp, setOf(bare)), "没前缀的写法应能匹配")
        assertTrue(HostKeyFingerprint.matchesAny(fp, setOf("sha256:$bare=")), "大小写与 = 填充不应影响匹配")
        assertFalse(HostKeyFingerprint.matchesAny(fp, setOf(HostKeyFingerprint.dummy("别的密钥"))))
    }

    @Test
    fun `isValid 只判形状：有无前缀都行，长度与字母表不对就拒绝`() {
        val fp = realPublicKeySshKeygenFingerprint
        val bare = fp.removePrefix("SHA256:")
        assertTrue(HostKeyFingerprint.isValid(fp), "probe 输出的指纹必须被判为合法")
        assertTrue(HostKeyFingerprint.isValid(bare), "没前缀也应接受（与 normalize 同一条规则）")
        assertTrue(HostKeyFingerprint.isValid("sha256:$bare="), "大小写与 = 填充不应影响形状判定")
        assertFalse(HostKeyFingerprint.isValid(""), "空串不合法")
        assertFalse(HostKeyFingerprint.isValid("SHA256:"), "只有前缀不合法")
        assertFalse(HostKeyFingerprint.isValid("SHA256:AAAA"), "解出来不是 32 字节 ⇒ 不合法")
        assertFalse(
            HostKeyFingerprint.isValid("SHA256:" + "A".repeat(42) + "-"),
            "含 URL-safe 字母表（`-`/`_`）不算合法：我们的指纹输出是标准 base64",
        )
    }

    @Test
    fun `known_hosts 行按 OpenSSH 约定拼写——非 22 端口要用方括号`() {
        assertEquals(
            "[10.0.0.9]:830 ${PublicKeyEntry.toString(realPublicKey)}",
            HostKeyFingerprint.knownHostsLine("10.0.0.9", 830, realPublicKey),
            "NETCONF 用 830；写成不带方括号的形式会『明明加了条目却仍被拒绝』，极难查",
        )
        assertEquals(
            "10.0.0.9 ${PublicKeyEntry.toString(realPublicKey)}",
            HostKeyFingerprint.knownHostsLine("10.0.0.9", 22, realPublicKey),
        )
    }

    // ========================================================================
    // 2. Fingerprints 策略
    // ========================================================================

    @Test
    fun `空指纹白名单被拒绝构造——fail-closed 而不是"接受一切"`() {
        val e =
            assertThrows(IllegalArgumentException::class.java) {
                HostKeyPolicy.Fingerprints(emptySet())
            }
        assertTrue(e.message!!.contains("InsecureAcceptAnyHostKey"), "要指出正确的替代做法：${e.message}")
    }

    @Test
    fun `指纹白名单：匹配放行、不匹配拒绝并记下现场`() {
        val (ok, _) = verifierFor(HostKeyPolicy.Fingerprints(setOf(realPublicKeySshKeygenFingerprint)))
        assertTrue(ok.verifyServerKey(null, null, realPublicKey))
        assertEquals(null, ok.rejection(), "放行时不应留下拒绝现场")

        val (bad, _) = verifierFor(HostKeyPolicy.Fingerprints(setOf(HostKeyFingerprint.dummy("x"))))
        assertFalse(bad.verifyServerKey(null, null, realPublicKey))
        val r = bad.rejection()
        assertNotNull(r)
        assertEquals(realPublicKeySshKeygenFingerprint, r!!.fingerprint, "拒绝现场必须带上对端实际指纹")
        assertTrue(r.reason.contains("白名单"), r.reason)
        assertTrue(r.knownHostsLine.startsWith("127.0.0.1:830") || r.knownHostsLine.startsWith("[127.0.0.1]:830"))
    }

    // ========================================================================
    // 3. known_hosts 策略（严格）
    // ========================================================================

    @Test
    fun `known_hosts：未登记的主机被拒绝（fail-closed）`() {
        val file = tempDir().resolve("known_hosts")
        Files.write(file, "# 空文件\n".toByteArray())
        val (v, _) = verifierFor(HostKeyPolicy.KnownHosts(file))

        assertFalse(v.verifyServerKey(null, null, realPublicKey), "未登记 = 未知主机 = 必须拒绝")
        assertTrue(v.rejection()!!.reason.contains("没有"), v.rejection()!!.reason)
    }

    @Test
    fun `known_hosts：密钥匹配则放行`() {
        val file = tempDir().resolve("known_hosts")
        Files.write(
            file,
            (HostKeyFingerprint.knownHostsLine("127.0.0.1", 830, realPublicKey) + "\n").toByteArray(),
        )
        val (v, _) = verifierFor(HostKeyPolicy.KnownHosts(file))
        assertTrue(v.verifyServerKey(null, null, realPublicKey))
    }

    @Test
    fun `known_hosts：密钥变更被拒绝，且原因说明"不一致"`() {
        val file = tempDir().resolve("known_hosts")
        // 文件里记的是**另一把**密钥
        Files.write(
            file,
            (HostKeyFingerprint.knownHostsLine("127.0.0.1", 830, anotherPublicKey()) + "\n").toByteArray(),
        )
        val (v, _) = verifierFor(HostKeyPolicy.KnownHosts(file))

        assertFalse(v.verifyServerKey(null, null, realPublicKey))
        val reason = v.rejection()!!.reason
        assertTrue(reason.contains("不一致"), "原因要指向「密钥不一致」（可能是中间人）：$reason")
    }

    @Test
    fun `信任库文件不存在时拒绝——文件还没有不等于没记录就放行`() {
        // ⚠️ 这是新部署最常见的状态：known_hosts 还没建。此时**必须**拒绝。
        //    若把"文件不存在"实现成"没有记录所以放行"，"删掉设备条目"就成了绕过校验的捷径，
        //    而且它看起来像正常的首次纳管。
        val missing = tempDir().resolve("还没有这个文件")
        val (v, _) = verifierFor(HostKeyPolicy.KnownHosts(missing))

        assertFalse(v.verifyServerKey(null, null, realPublicKey), "信任库不存在时不得放行")
        assertTrue(v.rejection()!!.reason.contains("不存在"), v.rejection()!!.reason)
    }

    @Test
    fun `信任库不可读时拒绝——不得把"读不到"当成"没记录所以放行"`() {
        val dir = tempDir()
        // 把路径指向一个**目录**：读取必然失败。
        val (v, _) = verifierFor(HostKeyPolicy.KnownHosts(dir))
        assertFalse(v.verifyServerKey(null, null, realPublicKey))
        assertTrue(v.rejection() != null)
    }

    @Test
    fun `TOFU：信任库不可读时必须拒绝，而不是读不到就重新信任`() {
        // ⚠️⚠️ 这条钉的是一个很隐蔽的失效模式：若把"读失败"当成"没有记录"，
        //    TOFU 会把读不到的信任库**当成首次纳管**——攻击者只要让文件不可读
        //    （改权限/挂载变化/备份还原出错），就能让它接受任意密钥。
        //    这里刻意造"不可读但**可写**"的文件（模式 0200=owner 只写）：落盘不会失败，
        //    因此拒绝只能来自"读失败必须 fail-closed"这一条规则，别的路径都解释不了它。
        val store = tempDir().resolve("tofu_unreadable")
        Files.createFile(store)
        // ⚠️⚠️ 【不要用 runCatching 吞掉这一步】
        //    第一版的写法是 `runCatching { setPosixFilePermissions("w-------") }`——
        //    那个字符串只有 8 位（合法形态是 9 位 `rwxrwxrwx`），于是 setPosixFilePermissions
        //    抛 IllegalArgumentException 被**静默吞掉**，文件仍是可读的，用例随即
        //    `if (Files.isReadable) return` 提前返回 → 一条**永远不跑任何断言**的测试。
        //    变异验证（把"读失败"改成"当成没有记录"）因此存活——这条空洞是那样被发现的。
        //    现在：权限设不上就明确失败；设上了但读得到（以 root 运行）就明确**跳过**。
        val posixSupported =
            java.nio.file.FileSystems
                .getDefault()
                .supportedFileAttributeViews()
                .contains("posix")
        org.junit.jupiter.api.Assumptions.assumeTrue(
            posixSupported,
            "文件系统不支持 POSIX 权限位，构造不出「不可读的信任库」——本用例无法验证",
        )
        Files.setPosixFilePermissions(
            store,
            // ⚠️ 必须用 EnumSet 表达"只写"：`PosixFilePermissions.fromString("w--------")`
            //    会抛 IllegalArgumentException（该 API 要求每个三元组形如 [r-][w-][x-]，
            //    首字符只能是 'r' 或 '-'）。踩过一次，症状见下方注释。
            java.util.EnumSet.of(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE),
        )
        org.junit.jupiter.api.Assumptions.assumeFalse(
            Files.isReadable(store),
            "以 root 运行时权限位不生效，本用例无法验证（明确跳过，而不是给假绿灯）",
        )

        val (v, warnings) = verifierFor(HostKeyPolicy.TrustOnFirstUse(store))
        assertFalse(
            v.verifyServerKey(null, null, realPublicKey),
            "读不到信任库时必须拒绝；若这里放行，等于「改权限即可让 TOFU 接受任意密钥」",
        )
        assertTrue(v.rejection()!!.reason.contains("无法读取"), v.rejection()!!.reason)
        assertTrue(warnings.isEmpty(), "安全路径不应告警：$warnings")
    }

    // ========================================================================
    // 4. TOFU：必须持久化 + 变更拒绝（防"假安全"）
    // ========================================================================

    @Test
    fun `TOFU：首次信任落盘并放行，落盘内容可直接复用`() {
        val file = tempDir().resolve("tofu_known_hosts")
        val (v, _) = verifierFor(HostKeyPolicy.TrustOnFirstUse(file))

        assertTrue(v.verifyServerKey(null, null, realPublicKey), "首次见到应信任并放行")
        assertTrue(Files.exists(file), "★ 必须落盘：不落盘的 TOFU 等于不校验（本任务要防的假安全）")

        val content = Files.readString(file)
        assertTrue(
            content.contains(HostKeyFingerprint.knownHostsLine("127.0.0.1", 830, realPublicKey)),
            "落盘内容应是可直接复用的 known_hosts 行：$content",
        )

        // 再连一次：应走"命中已有条目"的路径（仍放行）
        val (v2, _) = verifierFor(HostKeyPolicy.TrustOnFirstUse(file))
        assertTrue(v2.verifyServerKey(null, null, realPublicKey))
        assertEquals(null, v2.rejection())
    }

    @Test
    fun `★ TOFU：第二次连接若密钥变了必须拒绝（这条是防"假安全"的核心断言）`() {
        val file = tempDir().resolve("tofu_known_hosts")
        val (first, _) = verifierFor(HostKeyPolicy.TrustOnFirstUse(file))
        assertTrue(first.verifyServerKey(null, null, realPublicKey))

        // 换了密钥的"同一台设备"：必须被拒。
        val (second, _) = verifierFor(HostKeyPolicy.TrustOnFirstUse(file))
        assertFalse(
            second.verifyServerKey(null, null, anotherPublicKey()),
            "已信任主机换密钥必须拒绝；若这里放行，就说明信任库没被真正使用（假安全）",
        )
        assertTrue(second.rejection()!!.reason.contains("不一致"), second.rejection()!!.reason)
    }

    @Test
    fun `TOFU：落盘失败时拒绝连接——宁可不连，也不静默信任`() {
        val blockedParent = tempDir().resolve("a-regular-file")
        Files.write(blockedParent, "not a directory".toByteArray())
        val file = blockedParent.resolve("known_hosts") // 父路径是普通文件 → 建目录/写入必失败

        val (v, _) = verifierFor(HostKeyPolicy.TrustOnFirstUse(file))
        assertFalse(v.verifyServerKey(null, null, realPublicKey), "无法持久化 = 无法保证后续校验 = 拒绝")
        assertTrue(v.rejection()!!.reason.contains("写入失败"), v.rejection()!!.reason)
    }

    // ========================================================================
    // 5. 逃生口：必须告警，且名字就写着不安全
    // ========================================================================

    @Test
    fun `InsecureAcceptAnyHostKey 放行一切，但必须打 WARN`() {
        val (v, warnings) = verifierFor(HostKeyPolicy.InsecureAcceptAnyHostKey)
        assertTrue(v.verifyServerKey(null, null, realPublicKey))
        assertTrue(v.verifyServerKey(null, null, anotherPublicKey()), "逃生口对任何密钥都放行（它就是不校验）")
        assertTrue(warnings.isNotEmpty(), "启用逃生口必须告警，不能静默")
        assertTrue(warnings.any { it.contains("未校验") && it.contains("仅限开发/测试") }, "告警要说清风险与适用范围：$warnings")
        assertTrue(HostKeyPolicy.InsecureAcceptAnyHostKey.describe().contains("Insecure"), "名字与描述都要写着不安全")
    }

    // ========================================================================
    // 6. 日志/toString：遮蔽一致性
    // ========================================================================

    @Test
    fun `配置的 toString 遮蔽口令，且主机密钥策略只打印文件名不泄漏目录`() {
        val cfg =
            NetconfConnectConfig(
                host = "10.0.0.9",
                username = "u",
                password = "超级机密口令",
                hostKeyPolicy = HostKeyPolicy.KnownHosts(Path.of("/home/someone/.ssh/known_hosts")),
            )
        val s = cfg.toString()
        assertFalse(s.contains("超级机密口令"), "口令必须被遮蔽：$s")
        assertTrue(s.contains("password=***"))
        assertFalse(s.contains("/home/someone"), "完整路径会泄漏账号名与目录布局：$s")
        assertTrue(s.contains("known_hosts"), "但要能看出用的是哪个信任库（文件名）：$s")

        // 指纹白名单只打印个数（指纹本身不是秘密，但不必每条日志甩一串）
        val fpCfg = cfg.copy(hostKeyPolicy = HostKeyPolicy.Fingerprints(setOf(realPublicKeySshKeygenFingerprint)))
        assertTrue(fpCfg.toString().contains("Fingerprints(1 个)"), fpCfg.toString())
        assertFalse(fpCfg.toString().contains(realPublicKeySshKeygenFingerprint))
    }

    @Test
    fun `默认策略是严格 known_hosts 且会校验（fail-closed）`() {
        val default = HostKeyPolicy.DEFAULT
        assertTrue(default is HostKeyPolicy.KnownHosts, "默认必须是严格 known_hosts：$default")
        assertFalse(default is HostKeyPolicy.InsecureAcceptAnyHostKey, "默认绝不能是「不校验」")
        assertFalse(default is HostKeyPolicy.TrustOnFirstUse, "默认也不能是 TOFU（首次连接无保护）")

        // 且默认路径可被系统属性覆盖（否则测试/容器只能去写开发机的 ~/.ssh）
        val override = tempDir().resolve("custom_known_hosts")
        val old = System.getProperty(HostKeyPolicy.KNOWN_HOSTS_PROPERTY)
        try {
            System.setProperty(HostKeyPolicy.KNOWN_HOSTS_PROPERTY, override.toString())
            assertEquals(override, HostKeyPolicy.defaultKnownHostsPath())
        } finally {
            if (old == null) {
                System.clearProperty(HostKeyPolicy.KNOWN_HOSTS_PROPERTY)
            } else {
                System.setProperty(HostKeyPolicy.KNOWN_HOSTS_PROPERTY, old)
            }
        }
    }
}

/**
 * TOFU 首次信任的**并发**语义（2026-11-02 审计发现）。
 *
 * 独立成组：两个并发首连若各自看到空文件，会各写一条主机密钥，
 * 此后"匹配任意一条即放行" ⇒ TOFU 退化成多密钥白名单。
 */
class TofuFirstUseRaceTest {
    private fun keyOf(vararg seeds: Int): java.security.PublicKey {
        val gen = java.security.KeyPairGenerator.getInstance("RSA")
        gen.initialize(2048, java.security.SecureRandom().apply { setSeed(seeds.fold(0L) { a, b -> a * 31 + b }) })
        return gen.generateKeyPair().public
    }

    @Test
    @DisplayName("★★ 两个并发首连：只能写入**一条**，另一个必须被拒")
    fun `并发首次信任只允许一个指纹`(
        @org.junit.jupiter.api.io.TempDir dir: java.nio.file.Path,
    ) {
        val store = dir.resolve("known_hosts")
        val k1 = keyOf(1)
        val k2 = keyOf(2)
        val threads = 2
        val start = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(threads)
        val accepted =
            java.util.concurrent.atomic
                .AtomicInteger(0)
        val pool =
            java.util.concurrent.Executors
                .newFixedThreadPool(threads)

        listOf(k1, k2).forEach { key ->
            pool.submit {
                val verifier =
                    HostKeyVerifiers.create(
                        HostKeyPolicy.TrustOnFirstUse(store),
                        "127.0.0.1",
                        830,
                    ) { }
                start.await()
                if (verifier.verifyServerKey(null, null, key)) {
                    accepted.incrementAndGet()
                }
                done.countDown()
            }
        }
        start.countDown()
        check(done.await(30, java.util.concurrent.TimeUnit.SECONDS)) { "并发验证超时" }
        pool.shutdownNow()

        assertEquals(
            1,
            accepted.get(),
            "两个不同主机密钥并发首连只能有一个被信任；" +
                "都放行意味着 TOFU 变成了多密钥白名单（accepted=" + accepted.get() + "）",
        )
        val lines =
            java.nio.file.Files
                .readAllLines(store)
                .filter { it.isNotBlank() }
        assertEquals(1, lines.size, "信任库里只能有一条记录，实际：" + lines)
    }
}
