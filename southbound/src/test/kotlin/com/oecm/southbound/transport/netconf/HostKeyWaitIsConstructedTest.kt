/*
 * OECM — southbound / transport / netconf（测试）
 * ★★ 主机密钥"被拒"这条路**不许靠超时收尾**（t77）
 *
 * ============================================================================
 * 【这条网防的是什么：白等超时】
 *
 * 事故现场：southbound 一个模块占了全仓测试时间的 **77%**（237.6s / 308.5s），
 * 其中 **9 条用例占 240 秒**，耗时是整齐的 `30.0x`（凭据那条路）与 `10.0x`（取指纹那条路）——
 * **那不是"在干活"，是"在等超时"**。
 *
 * 逐段计时（t77 诊断）钉死了位置：
 * ```
 * accepted-30s startClientMs=23 connectVerifyMs=25 waitForMs=68    totalMs=120
 * rejected-30s startClientMs=0  connectVerifyMs=1  waitForMs=30000 totalMs=30003
 * rejected-3s  startClientMs=0  connectVerifyMs=2  waitForMs=2999  totalMs=3001  ← 换 3 秒就是 3 秒
 * ```
 * ⇒ 根因：等待方等的是 **MINA 的状态机**（`WAIT_AUTH`），而**主机密钥被拒时 MINA 不会把会话
 *   推进到那个状态**（KEX 当场中止）⇒ 等待方吃满自己的超时。而"校验已判定"这个事实在
 *   **~1ms** 就落在校验器里了 ⇒ **那 30 秒是白等**，不是在等任何会变的东西。
 *
 * 【修法】等**校验器里的门闩**（`HostKeyVerifier.awaitDecision`），不是等状态机：
 * 构造式唤醒（`CountDownLatch`），没有 sleep、没有轮询，**超时一个数字都没改**。
 *
 * 【这条网的判据（为什么它不是"押在墙上时钟上"）】
 *   **相对**判据：把 `connectTimeoutMillis` 设成 10 秒（判据之外的环境容忍度），
 *   断言"被拒"这条路在 **1.5 秒**内返回 ⇒ 若等待由超时收尾，这里必然 ≈10 秒 ⇒ 红。
 *   ⚠️ 它断言的不是"机器有多快"，而是"**等待是被构造叫醒的，不是被超时终结的**"：
 *      前者与 timeout 无关（1ms 级），后者与 timeout 相等（秒级）——两者相差三个数量级。
 * ============================================================================
 */
package com.oecm.southbound.transport.netconf

import com.oecm.mockdevice.MockDeviceConfig
import com.oecm.mockdevice.startMockDevice
import com.oecm.plugin.Rpc
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class HostKeyWaitIsConstructedTest {
    private val dataXml = "<components><component><name>PORT-1-1-1</name></component></components>"

    /**
     * 判据之外的环境容忍度：**故意给得很大**。
     * 这样"靠超时收尾"的实现会在这里花掉 ≈[TOLERANCE_MS]，与"被构造叫醒"相差三个数量级。
     */
    private val toleranceMs = 10_000L

    /** 若等待由超时收尾，耗时会逼近 [toleranceMs]；构造式唤醒是毫秒级。 */
    private val mustBeFasterThanMs = 1_500L

    @Test
    @DisplayName("★★ 主机密钥被拒：必须由「校验已判定」叫醒，不许等满 connectTimeout")
    fun `rejection must not burn the timeout`() {
        startMockDevice(MockDeviceConfig(port = 0, dataXml = dataXml)).use { dev ->
            val bogus = HostKeyPolicy.Fingerprints(setOf(HostKeyFingerprint.dummy("bogus-${System.nanoTime()}")))
            val config =
                NetconfConnectConfig(
                    host = dev.host,
                    port = dev.port,
                    username = dev.username,
                    password = dev.password,
                    connectTimeoutMillis = toleranceMs,
                    idleTimeoutMillis = toleranceMs,
                    hostKeyPolicy = bogus,
                )
            val transport = NetconfSshTransport(config)
            try {
                val started = System.nanoTime()
                val e =
                    org.junit.jupiter.api.Assertions.assertThrows(NetconfHostKeyException::class.java) {
                        runBlocking { transport.rpc(Rpc(NetconfRpcTemplates.get(), "get-all")) }
                    }
                val elapsed = (System.nanoTime() - started) / 1_000_000
                assertTrue(e.fingerprint.startsWith("SHA256:"), "拒绝现场仍要完整：${e.fingerprint}")
                assertTrue(
                    elapsed < mustBeFasterThanMs,
                    "★ 等待被超时收尾了：connectTimeout=$toleranceMs ms，而拒绝路径用了 ${elapsed}ms。" +
                        "「主机密钥被拒」这个事实在 ~1ms 就落定了，等待方必须由**构造**叫醒" +
                        "（HostKeyVerifier.awaitDecision 的门闩），而不是靠 WAIT_AUTH + 超时。" +
                        "⚠️ 不许改成「把超时调小」：那是把白等换短，不是把等待换成构造。",
                )
            } finally {
                transport.close()
            }
        }
    }

    @Test
    @DisplayName("★★ 取指纹入口（不认证）：拒绝判定同样必须立刻返回，不许等满 connectTimeout")
    fun `probe rejection must not burn the timeout`() {
        startMockDevice(MockDeviceConfig(port = 0, dataXml = dataXml)).use { dev ->
            val bogus = HostKeyPolicy.Fingerprints(setOf(HostKeyFingerprint.dummy("bogus-${System.nanoTime()}")))
            val request =
                HostKeyProbeRequest(
                    host = "127.0.0.1",
                    port = dev.port,
                    connectTimeoutMillis = toleranceMs,
                    hostKeyPolicy = bogus,
                )
            val started = System.nanoTime()
            val presented = HostKeyProbe.probe(request)
            val elapsed = (System.nanoTime() - started) / 1_000_000
            assertEquals(false, presented.trusted, "指纹不在白名单 ⇒ 只能是「不受信」，不是异常")
            assertTrue(presented.fingerprint.startsWith("SHA256:"), presented.toString())
            assertTrue(
                elapsed < mustBeFasterThanMs,
                "★ 取指纹那条路也在等超时：${elapsed}ms（容忍度 $toleranceMs ms）——" +
                    "「校验已判定」是构造，不是状态机（见本文件头的时间线）。",
            )
        }
    }

    @Test
    @DisplayName("反向对照：密钥相符时同样立刻返回（别把修复做成「只在失败路径快」）")
    fun `acceptance is fast too`() {
        startMockDevice(MockDeviceConfig(port = 0, dataXml = dataXml)).use { dev ->
            val policy = HostKeyPolicy.InsecureAcceptAnyHostKey
            val request =
                HostKeyProbeRequest(
                    host = "127.0.0.1",
                    port = dev.port,
                    connectTimeoutMillis = toleranceMs,
                    hostKeyPolicy = policy,
                )
            val started = System.nanoTime()
            val presented = HostKeyProbe.probe(request)
            val elapsed = (System.nanoTime() - started) / 1_000_000
            assertTrue(presented.trusted, presented.toString())
            assertTrue(elapsed < mustBeFasterThanMs, "接受路径也必须在毫秒级：${elapsed}ms")
        }
    }
}
