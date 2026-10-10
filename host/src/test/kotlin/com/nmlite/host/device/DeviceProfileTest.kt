package com.nmlite.host.device

import com.nmlite.host.security.CredentialStore
import com.nmlite.host.security.resetForTest
import com.nmlite.host.whitelist.DeviceWhitelist
import com.nmlite.host.whitelist.AdmissionDecision
import com.nmlite.southbound.transport.netconf.HostKeyPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path

/**
 * 设备档案（纳管）与建连闸门。
 *
 * ⚠️ 本组测试盯的是**三条 fail-closed 不变量**，而不是"字段能不能存"：
 *    ① 缺信任锚 ⇒ 拒连（不退回"不校验对端"）
 *    ② §9.7 三维不全 ⇒ 拒连（空白名单/未知维度**不得**表现为放行）
 *    ③ 型号未知（§11.2-B4）与型号不允许**分开报**（修法不同）
 *    任何一条被"顺手放松"，本组都会红。
 */
class DeviceProfileTest {

    private val whitelist = DeviceWhitelist.of(
        allowedSegments = listOf("10.1.0.0/16"),
        vendors = mapOf("huawei" to listOf("TKP1OM256", "TKP1OMC")),
    )

    private val env = mapOf(
        "NMLITE_DEVICE_10_1_0_7_USERNAME" to "netops",
        "NMLITE_DEVICE_10_1_0_7_PASSWORD" to "s3cret",
    )

    private fun profile(
        id: String = "ocs-1",
        host: String = "10.1.0.7",
        vendor: String? = "huawei",
        model: String? = "TKP1OM256",
        hostKey: HostKeyPolicy? = HostKeyPolicy.KnownHosts(Path.of("/etc/nmlite/known_hosts")),
        credential: CredentialRef = CredentialRef.Env(host),
    ) = DeviceProfile(
        id = id,
        host = host,
        vendor = vendor,
        model = model,
        credential = credential,
        hostKey = hostKey,
    )

    @AfterEach
    fun reset() = CredentialStore.resetForTest()

    // ======================================================================
    // 允许路径
    // ======================================================================

    @Test
    @DisplayName("★ 五要素齐全 ⇒ 允许建连，并带上**凭据与信任锚**（调用方据此建链）")
    fun `完整档案允许建连`() {
        val registry = DeviceRegistry.of(listOf(profile()), whitelist)

        val decision = registry.decide("ocs-1", env::get)

        val allowed = assertInstanceOf(ConnectDecision.Allowed::class.java, decision) as ConnectDecision.Allowed
        assertEquals("10.1.0.7", allowed.profile.host)
        assertEquals(830, allowed.profile.port)
        assertEquals("netops", allowed.credential.username)
        assertInstanceOf(HostKeyPolicy.KnownHosts::class.java, allowed.hostKey)
        assertEquals(listOf("ocs-1"), registry.ids)
    }

    @Test
    @DisplayName("档案表：重复 id 直接拒绝构造（一个 id 只能有一份档案 = 单一事实来源）")
    fun `重复 id 拒绝构造`() {
        val e = assertThrows<IllegalArgumentException> {
            DeviceRegistry.of(listOf(profile(), profile(host = "10.1.0.8")), whitelist)
        }
        assertTrue(e.message!!.contains("重复"), e.message)
    }

    @Test
    @DisplayName("档案要么给值、要么给 null（未知）；空串会被当成「不匹配」而错误信息说不清")
    fun `空串不是未知`() {
        assertThrows<IllegalArgumentException> { profile(vendor = "  ".trim()) }
        assertThrows<IllegalArgumentException> { profile(model = "") }
        assertThrows<IllegalArgumentException> { profile(host = "") }
        assertThrows<IllegalArgumentException> { profile(id = "") }
    }

    // ======================================================================
    // ① 信任锚
    // ======================================================================

    @Test
    @DisplayName("★ 未配置主机密钥策略 ⇒ 拒连（HOST_KEY_UNCONFIGURED）——**其余四项全满足也照样拒**")
    fun `缺信任锚拒连`() {
        val registry = DeviceRegistry.of(listOf(profile(hostKey = null)), whitelist)

        val refused = assertInstanceOf(
            ConnectDecision.Refused::class.java,
            registry.decide("ocs-1", env::get),
        ) as ConnectDecision.Refused
        assertEquals(RefusalReason.HOST_KEY_UNCONFIGURED, refused.reason)
        // 不得出现"悄悄不校验"的暗示：修法里要写清三种信任锚
        assertTrue(refused.fixHint.contains("known_hosts"), refused.fixHint)
        assertTrue(refused.fixHint.contains("指纹") || refused.fixHint.contains("TOFU"), refused.fixHint)
        assertTrue(refused.detail.contains("没有对端主机密钥策略"), refused.detail)
    }

    // ======================================================================
    // ② §9.7 三维
    // ======================================================================

    @Test
    @DisplayName("★ 空白名单 ⇒ 拒连（IP_NOT_ALLOWED）：误配必须表现为『连不上』，不是『全放行』")
    fun `空白名单拒连`() {
        val empty = DeviceWhitelist.of(emptyList(), emptyMap())
        val registry = DeviceRegistry.of(listOf(profile()), empty)

        val refused = assertInstanceOf(
            ConnectDecision.Refused::class.java,
            registry.decide("ocs-1", env::get),
        ) as ConnectDecision.Refused
        assertEquals(RefusalReason.IP_NOT_ALLOWED, refused.reason)
        assertTrue(refused.detail.contains("空白名单"), refused.detail)
    }

    @Test
    @DisplayName("IP 段不在白名单 ⇒ 拒连（建连前就拦下，不先连接再拒绝）")
    fun `段外地址拒连`() {
        val registry = DeviceRegistry.of(listOf(profile(host = "10.9.9.9")), whitelist)
        val refused = assertInstanceOf(
            ConnectDecision.Refused::class.java,
            registry.decide("ocs-1", env::get),
        ) as ConnectDecision.Refused
        assertEquals(RefusalReason.IP_NOT_ALLOWED, refused.reason)
    }

    @Test
    @DisplayName("★ §11.2-B4：型号未知 ⇒ MODEL_UNKNOWN（**不是** MODEL_NOT_ALLOWED），修法是『去量设备并登记』")
    fun `型号未知是独立原因`() {
        val registry = DeviceRegistry.of(listOf(profile(model = null)), whitelist)

        val refused = assertInstanceOf(
            ConnectDecision.Refused::class.java,
            registry.decide("ocs-1", env::get),
        ) as ConnectDecision.Refused
        assertEquals(RefusalReason.MODEL_UNKNOWN, refused.reason)
        assertTrue(refused.detail.contains("11.2-B4"), refused.detail)
        // ★ 不得建议"放宽白名单"来绕过：那是取消 §9.7 的第三维
        assertTrue(refused.fixHint.contains("整机型号"), refused.fixHint)
        assertTrue(refused.fixHint.contains("不要"), "必须明确否掉『放宽白名单』这条歧路：${refused.fixHint}")
        assertFalse(refused.fixHint.contains("任意型号，直接放行"), refused.fixHint)
    }

    @Test
    @DisplayName("已登记但白名单里没有的型号 ⇒ MODEL_NOT_ALLOWED（与『未知』分开：这台不该纳管）")
    fun `型号不允许与未知分开`() {
        val registry = DeviceRegistry.of(listOf(profile(model = "P1OMC")), whitelist)
        val refused = assertInstanceOf(
            ConnectDecision.Refused::class.java,
            registry.decide("ocs-1", env::get),
        ) as ConnectDecision.Refused
        assertEquals(RefusalReason.MODEL_NOT_ALLOWED, refused.reason)
        assertTrue(refused.detail.contains("TKP1OM256"), "要列出该厂商允许的型号：${refused.detail}")
    }

    @Test
    @DisplayName("厂商未知 / 厂商不在白名单 ⇒ VENDOR_NOT_ALLOWED（未知维度永远无法满足合取）")
    fun `厂商未知或不允许`() {
        val cases = listOf("（未知）" to profile(vendor = null), "cisco" to profile(vendor = "cisco"))
        for ((label, p) in cases) {
            val registry = DeviceRegistry.of(listOf(p), whitelist)
            val refused = assertInstanceOf(
                ConnectDecision.Refused::class.java,
                registry.decide("ocs-1", env::get),
            ) as ConnectDecision.Refused
            assertEquals(RefusalReason.VENDOR_NOT_ALLOWED, refused.reason, "厂商=$label")
        }
    }

    @Test
    @DisplayName("档案 id 不存在 ⇒ UNKNOWN_DEVICE，并列出在册 id 便于对照")
    fun `未知设备`() {
        val registry = DeviceRegistry.of(listOf(profile()), whitelist)
        val refused = assertInstanceOf(
            ConnectDecision.Refused::class.java,
            registry.decide("nope", env::get),
        ) as ConnectDecision.Refused
        assertEquals(RefusalReason.UNKNOWN_DEVICE, refused.reason)
        assertTrue(refused.detail.contains("ocs-1"), refused.detail)
    }

    // ======================================================================
    // 凭据（§9.2）
    // ======================================================================

    @Test
    @DisplayName("★ 凭据取不到 ⇒ CREDENTIAL_UNAVAILABLE，且修法指向**注入进程**而不是写进配置文件（§9.2）")
    fun `凭据不可用`() {
        val registry = DeviceRegistry.of(listOf(profile()), whitelist)
        val refused = assertInstanceOf(
            ConnectDecision.Refused::class.java,
            registry.decide("ocs-1", { null }),
        ) as ConnectDecision.Refused
        assertEquals(RefusalReason.CREDENTIAL_UNAVAILABLE, refused.reason)
        assertTrue(refused.fixHint.contains("不要"), refused.fixHint)
        assertTrue(refused.fixHint.contains("配置文件"), refused.fixHint)
    }

    @Test
    @DisplayName("★ 档案里没有口令本体：只放引用；打印档案也不泄漏（§9.2 的守护）")
    fun `凭据不落档案`() {
        val p = profile(credential = CredentialRef.Store("ocs-1"))
        // 档案的**所有**字段里都不含口令（引用只是"去哪取"）
        val rendered = p.toString()
        assertFalse(rendered.contains("s3cret"), rendered)
        // 打印出来的只有"引用"本身（data class 的 toString），没有口令
        assertTrue(rendered.contains("Store(storeKey=ocs-1)"), rendered)
        // 引用可以描述自己，但描述里不得含口令/端口等细节
        assertTrue(p.credential.describe().contains("credential-store:ocs-1"), p.credential.describe())
        assertFalse(p.credential.describe().contains("s3cret"))
    }

    @Test
    @DisplayName("凭据引用两条既有通路都经过 CredentialStore：Store 与 Env")
    fun `凭据引用两条通路`() {
        CredentialStore.fromEnvironment("10.1.0.7", env::get)
        val viaStore = DeviceRegistry.of(listOf(profile(credential = CredentialRef.Store("10.1.0.7"))), whitelist)
        val d1 = assertInstanceOf(ConnectDecision.Allowed::class.java, viaStore.decide("ocs-1", { null }))
        assertEquals("netops", d1.credential.username)

        val viaEnv = DeviceRegistry.of(listOf(profile(credential = CredentialRef.Env("10.1.0.7"))), whitelist)
        val d2 = assertInstanceOf(ConnectDecision.Allowed::class.java, viaEnv.decide("ocs-1", env::get))
        assertEquals("netops", d2.credential.username)
    }

    // ======================================================================
    // 终检（设备自报身份）
    // ======================================================================

    @Test
    @DisplayName("★ 终检用**设备自报**的厂商/型号：与档案不一致 ⇒ 不入册（白名单按自报值判）")
    fun `终检用设备自报值`() {
        val registry = DeviceRegistry.of(listOf(profile()), whitelist)

        assertEquals(
            AdmissionDecision.Admitted,
            registry.confirmAfterConnect("10.1.0.7", "huawei", "TKP1OM256"),
        )
        // 设备自报一个白名单外的型号 ⇒ 拒绝（不是"以档案为准"）
        assertInstanceOf(
            AdmissionDecision.ModelNotAllowed::class.java,
            registry.confirmAfterConnect("10.1.0.7", "huawei", "OTHER-MODEL"),
        )
        // 设备自报型号为空 ⇒ 拒绝（未知不得放行）
        assertInstanceOf(
            AdmissionDecision.ModelNotAllowed::class.java,
            registry.confirmAfterConnect("10.1.0.7", "huawei", null),
        )
        assertNotNull(registry.profile("ocs-1"))
    }

    @Test
    @DisplayName("admissionRequest 原样交出三要素（**不做任何补全**：null 就是 null）")
    fun `准入申请原样传递`() {
        val p = profile(vendor = null, model = null)
        val req = p.admissionRequest()
        assertEquals(null, req.vendor)
        assertEquals(null, req.model)
        assertEquals("10.1.0.7", req.host)
        assertFalse(p.isFullyEnumerated)
        assertTrue(profile().isFullyEnumerated)
    }
}
