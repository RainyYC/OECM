/*
 * OECM — southbound / transport / netconf (test)
 * ★★ "OECM 只用配置里那份口令认证" —— 挡住一个静默的、影响整条产品线的错
 *
 * ============================================================================
 * 【要防的是什么】
 *   `SshClient.setUpDefaultClient()` 在 `start()` 时发现 `keyIdentityProvider == null`
 *   就自动装 `DefaultClientIdentitiesWatcher` —— 它读**运行 OECM 那个账号**的
 *   `~/.ssh/id_*` 与 ssh-agent。而 MINA 的默认认证顺序是
 *   `[publickey, keyboard-interactive, password]`：**公钥排在口令前面**。
 *
 *   后果两条，都不产生任何报错：
 *     ① **凭据验证会说谎**：用户填的口令是错的，但只要运行账号的私钥被设备接受，
 *        认证就成功了 ⇒ 界面报"这份凭据可用"，而通过的根本不是它；
 *     ② **绕过最小权限账号**（§9.2）：审计里记的是配置的用户名，
 *        线上被认证的却是运维的个人密钥 —— 两者对不上，事后也无从看出。
 *
 * 【本文件给的是"机制"那一半证据】
 *   断言的是 [KeyIdentityProvider.EMPTY_KEYS_PROVIDER] **这个对象本身**被装上去了，
 *   而不是"它加载不出钥匙" —— 后者在 `~/.ssh` 为空的机器上**照样绿**，
 *   于是网就没牙了（而那正是"这台机器上恰好没配私钥"的假绿）。
 *   比对象身份，是与"这台机器上有没有私钥"无关的判据。
 *
 *   另一半（**线缆上真发生了什么**：设备侧收到的公钥认证请求数恒为 0）在
 *   app 侧的 `CredentialValidationTest` 里 —— 那里有一台真的假设备可以数。
 *   两条合起来：一条管"我们没装身份"，一条管"确实没走公钥"。
 *
 * ⚠️ 【为什么这条机制断言覆盖了**所有**传输路径，而不是只有探针那条】
 *   起客户端这件事**只有** [SshHandshake.startClient] 一处（见 `NetconfChannel.kt` 里
 *   那段"为什么要把这两步抽出来"）：`SshNetconfChannelFactory.open()` 与
 *   [HostKeyProbe] 都调它。⇒ 本用例钉住的是整个 southbound 的唯一入口。
 * ============================================================================
 */
package com.oecm.southbound.transport.netconf

import com.oecm.mockdevice.MockDeviceConfig
import com.oecm.mockdevice.startMockDevice
import org.apache.sshd.common.keyprovider.KeyIdentityProvider
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class SshIdentityDisciplineTest {
    @Test
    @DisplayName("★★★ startClient 造出来的客户端里没有「环境身份」（否则本机私钥会顶替配置的账号）")
    fun `no ambient identities are installed`() {
        val (client, verifier) =
            SshHandshake.startClient(
                host = "127.0.0.1",
                port = 65000,
                policy = HostKeyPolicy.InsecureAcceptAnyHostKey,
            )
        try {
            assertSame(
                KeyIdentityProvider.EMPTY_KEYS_PROVIDER,
                client.keyIdentityProvider,
                "客户端的身份提供者不是「空」那一个 ⇒ MINA 的默认 watcher（读 ~/.ssh 与 ssh-agent）被装上了：" +
                    "公钥认证会排在口令之前，并可能顶替配置里的账号",
            )
            // 夹具前提：verifier 真的被装上了（否则本用例可能压根没走到正常路径）
            assertTrue(
                verifier is HostKeyVerifier,
                "startClient 没有返回主机密钥校验器 ⇒ 夹具坏了，上面的断言也就没有意义",
            )
        } finally {
            client.stop()
        }
    }

    // ========================================================================
    // 二、仪器自检：那面"公钥认证次数"的计数器不是瞎的
    // ========================================================================

    @Test
    @DisplayName("★★★ 仪器自检：客户端**真的**递出公钥时，设备侧计数会涨（否则别处的「0 次」等于没断言）")
    fun `the publickey counter is not blind`() {
        // 【为什么必须自检，而不是直接相信别处的 `publickeyAuthAttempts == 0`】
        //   那个 0 有两种完全不同的来源：
        //     ① 我们确实没让它走公钥（**要证明的结论**）；
        //     ② 这面计数器压根不会涨（**仪器坏了**）—— 例如设备侧的公钥认证器
        //        只在"带签名的请求"上被调用，于是"探一下"这种无签名请求数不到。
        //   实测踩过一次同形的坑：本机 `~/.ssh` 只有 ed25519，而 MINA 没有 EdDSA 提供者，
        //   会把它们当"不支持的身份"丢掉 ⇒ 就算把修复退回去，客户端也递不出任何公钥、
        //   计数照样是 0。**在这种机器上，`== 0` 是一条没有牙的断言。**
        //   ⇒ 这条自检把"仪器会涨"钉死，于是别处的 0 才有意义。
        startMockDevice(MockDeviceConfig(port = 0)).use { dev ->
            // ★ RSA 是 MINA 内置支持的（不依赖外部 EdDSA 提供者），故这把钥匙一定会被真的递出去。
            val keyPair =
                java.security.KeyPairGenerator
                    .getInstance("RSA")
                    .apply { initialize(2048) }
                    .generateKeyPair()
            val (client, verifier) =
                SshHandshake.startClient(
                    host = dev.host,
                    port = dev.port,
                    policy = HostKeyPolicy.InsecureAcceptAnyHostKey,
                )
            try {
                val session =
                    SshHandshake.handshake(
                        client = client,
                        verifier = verifier,
                        host = dev.host,
                        port = dev.port,
                        timeoutMillis = TestBudget.WALL_CLOCK_TOLERANCE_MS,
                        userPlaceholder = dev.username,
                    )
                // 故意**显式**加一把公钥身份（mock 设备对所有公钥一律拒绝）：
                // 客户端于是必然会发出公钥认证请求 —— 那正是要被数到的东西。
                session.addPublicKeyIdentity(keyPair)
                session.addPasswordIdentity("definitely-wrong-${dev.password}")

                assertThrows(java.io.IOException::class.java) {
                    session.auth().verify(TestBudget.WALL_CLOCK_TOLERANCE_MS)
                }

                assertTrue(
                    dev.publickeyAuthAttempts >= 1,
                    "客户端递出了公钥，设备侧却一次都没数到 ⇒ 这面计数器是瞎的，" +
                        "别处所有 `publickeyAuthAttempts == 0` 的断言都等于没断言",
                )
                assertTrue(dev.passwordAuthAttempts >= 1, "口令认证这一路也要能被数到（两个方向都自检）")
            } finally {
                client.stop()
            }
        }
    }
}
