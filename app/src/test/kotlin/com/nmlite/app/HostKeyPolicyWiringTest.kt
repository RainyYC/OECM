package com.nmlite.app

import com.nmlite.host.security.CredentialStore
import com.nmlite.host.security.resetForTest
import com.nmlite.southbound.model.DeviceRef
import com.nmlite.southbound.transport.netconf.HostKeyPolicy
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * 对端主机密钥信任锚的装配接线（t12 的 fail-closed 修复在 app 侧）。
 *
 * ⚠️ 本组的重点不是"能配上"，而是**配不上时不许悄悄放行**：
 *    §9.2（最小权限账号）与 §9.7（纳管白名单）都拦不住中间人——
 *    前两者限制的是"认证后能干什么"与"连哪些地址"，而"把口令交给了谁"只能靠对端身份校验回答。
 *    所以"未配置信任锚"必须表现为**连不上 + 说清怎么配**，绝不能表现为"照常连上"。
 *
 * ⚠️ 这里的 `open()` 不会真的建连：它只构造 [com.nmlite.southbound.transport.netconf.NetconfSshTransport]
 *    与受管会话门面（懒建链），故无需设备、也不会等待网络。
 */
class HostKeyPolicyWiringTest {

    @TempDir
    lateinit var tmp: Path

    private val device = DeviceRef("10.1.0.1")

    @AfterEach
    fun reset() = CredentialStore.resetForTest()

    private fun env(): Map<String, String> = mapOf(
        "NMLITE_DEVICE_10_1_0_1_USERNAME" to "netops",
        "NMLITE_DEVICE_10_1_0_1_PASSWORD" to "s3cret",
    )

    private fun factory(policy: HostKeyPolicy?) = CredentialSessionFactory(
        env = env(),
        clock = java.time.Clock.systemUTC(),
        hostKeyPolicy = policy,
    )

    @Test
    @DisplayName("★ 未配置信任锚 ⇒ 拒绝建连并给出可读原因（**不得**退回『不校验对端』）")
    fun `未配置信任锚必须拒绝`() = runBlocking {
        val e = runCatching { factory(null).open(device) }.exceptionOrNull()
        assertInstanceOf(ConfigException::class.java, e, "应当是可读的配置错误，而不是连上了：$e")
        val message = e!!.message!!
        // 说清怎么配（三个键都要给出），否则运维只能读源码
        assertTrue(message.contains(ConfigKeys.HOSTKEY_KNOWN_HOSTS), message)
        assertTrue(message.contains(ConfigKeys.HOSTKEY_FINGERPRINTS), message)
        assertTrue(message.contains(ConfigKeys.HOSTKEY_TOFU), message)
        // 说清为什么不许退回不校验（§9.2 / §9.7 都拦不住中间人）
        assertTrue(message.contains("§9.2") && message.contains("§9.7"), message)
        assertTrue(message.contains("中间人"), message)
        // 并给出"确实要不校验"时的**显式**出路（名字里写着不安全）
        assertTrue(message.contains("InsecureAcceptAnyHostKey"), message)
        println(message)
    }

    @Test
    @DisplayName("配了 known_hosts / 指纹 ⇒ 能建出会话（懒建链，不触网），且会话可关闭")
    fun `配置后可以建会话`() = runBlocking {
        val knownHosts = tmp.resolve("known_hosts")
        Files.writeString(knownHosts, "")

        val s1 = factory(HostKeyPolicy.KnownHosts(knownHosts)).open(device)
        assertNotNull(s1.sessionId)
        assertEquals(device, s1.device)
        assertTrue(s1.isOpen)
        s1.close()
        assertTrue(!s1.isOpen)

        val s2 = factory(HostKeyPolicy.Fingerprints(setOf("SHA256:abc"))).open(device)
        assertTrue(s2.isOpen)
        s2.close()
    }

    @Test
    @DisplayName("配置解析：三种信任锚各自成型、互斥；未配置时为 null（不是某个默认策略）")
    fun `信任锚的配置解析`() {
        val knownHosts = AppConfigLoader.load(
            propertiesText = "${ConfigKeys.HOSTKEY_KNOWN_HOSTS}=/etc/nmlite/known_hosts",
        )
        assertInstanceOf(HostKeyPolicy.KnownHosts::class.java, knownHosts.hostKeyPolicyOrNull())

        val fingerprints = AppConfigLoader.load(
            propertiesText = "${ConfigKeys.HOSTKEY_FINGERPRINTS}=SHA256:aaa, SHA256:bbb",
        )
        val fp = assertInstanceOf(HostKeyPolicy.Fingerprints::class.java, fingerprints.hostKeyPolicyOrNull())
        assertEquals(setOf("SHA256:aaa", "SHA256:bbb"), fp.allowed)

        val tofu = AppConfigLoader.load(propertiesText = "${ConfigKeys.HOSTKEY_TOFU}=${tmp.resolve("tofu")}")
        assertInstanceOf(HostKeyPolicy.TrustOnFirstUse::class.java, tofu.hostKeyPolicyOrNull())

        // 未配置 ⇒ null：调用方据此**拒绝建连**，不得把 null 当成"不校验"
        assertEquals(null, AppConfigLoader.load(propertiesText = "").hostKeyPolicyOrNull())

        // 环境变量同样能配（容器部署）
        val viaEnv = AppConfigLoader.load(
            env = mapOf("NMLITE_HOSTKEY_KNOWN_HOSTS" to "/etc/nmlite/known_hosts.env"),
        )
        assertInstanceOf(HostKeyPolicy.KnownHosts::class.java, viaEnv.hostKeyPolicyOrNull())

        // 互斥：两个信任锚 = 信任决定含糊，启动期就拒绝
        val both = runCatching {
            AppConfigLoader.load(
                propertiesText = "${ConfigKeys.HOSTKEY_KNOWN_HOSTS}=/a\n${ConfigKeys.HOSTKEY_TOFU}=/b",
            )
        }.exceptionOrNull()
        assertInstanceOf(ConfigException::class.java, both, "两个信任锚应当被拒：$both")
        assertTrue(both!!.message!!.contains("信任"), both.message)
    }
}
