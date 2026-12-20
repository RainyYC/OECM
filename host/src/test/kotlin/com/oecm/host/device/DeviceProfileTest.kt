package com.oecm.host.device

import com.oecm.host.security.CredentialStore
import com.oecm.host.security.resetForTest
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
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
    private val env =
        mapOf(
            "OECM_DEVICE_10_1_0_7_USERNAME" to "netops",
            "OECM_DEVICE_10_1_0_7_PASSWORD" to "s3cret",
        )

    private fun profile(
        id: String = "ocs-1",
        host: String = "10.1.0.7",
        hostKey: HostKeyPolicy? = HostKeyPolicy.KnownHosts(Path.of("/etc/oecm/known_hosts")),
        credential: CredentialRef = CredentialRef.Env(host),
    ) = DeviceProfile(
        id = id,
        host = host,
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
        val registry = DeviceRegistry.of(listOf(profile()))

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
        val e =
            assertThrows<IllegalArgumentException> {
                DeviceRegistry.of(listOf(profile(), profile(host = "10.1.0.8")))
            }
        assertTrue(e.message!!.contains("重复"), e.message)
    }

    @Test
    @DisplayName("档案要么给值、要么给 null（未知）；空串会被当成「不匹配」而错误信息说不清")
    fun `空串不是未知`() {
        assertThrows<IllegalArgumentException> { profile(host = "") }
        assertThrows<IllegalArgumentException> { profile(id = "") }
    }

    // ======================================================================
    // ① 信任锚
    // ======================================================================

    @Test
    @DisplayName("★ 未配置主机密钥策略 ⇒ 拒连（HOST_KEY_UNCONFIGURED）——**其余四项全满足也照样拒**")
    fun `缺信任锚拒连`() {
        val registry = DeviceRegistry.of(listOf(profile(hostKey = null)))

        val refused =
            assertInstanceOf(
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
    @DisplayName("档案 id 不存在 ⇒ UNKNOWN_DEVICE，并列出在册 id 便于对照")
    fun `未知设备`() {
        val registry = DeviceRegistry.of(listOf(profile()))
        val refused =
            assertInstanceOf(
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
        val registry = DeviceRegistry.of(listOf(profile()))
        val refused =
            assertInstanceOf(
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
        val viaStore = DeviceRegistry.of(listOf(profile(credential = CredentialRef.Store("10.1.0.7"))))
        val d1 = assertInstanceOf(ConnectDecision.Allowed::class.java, viaStore.decide("ocs-1", { null }))
        assertEquals("netops", d1.credential.username)

        val viaEnv = DeviceRegistry.of(listOf(profile(credential = CredentialRef.Env("10.1.0.7"))))
        val d2 = assertInstanceOf(ConnectDecision.Allowed::class.java, viaEnv.decide("ocs-1", env::get))
        assertEquals("netops", d2.credential.username)
    }

    // ======================================================================
    // ======================================================================
    // ★ §9.7 已删除（t74）：这些用例钉住"删掉了什么"与"什么没被带走"
    // ======================================================================

    @Test
    @DisplayName("★★ 机读拒绝原因**恰好剩三条**（白名单那四个不再存在）：删干净了，没留影子")
    fun `拒绝原因只剩三条`() {
        assertEquals(
            setOf(
                RefusalReason.UNKNOWN_DEVICE,
                RefusalReason.HOST_KEY_UNCONFIGURED,
                RefusalReason.CREDENTIAL_UNAVAILABLE,
            ),
            RefusalReason.entries.toSet(),
            "§9.7 的 IP_NOT_ALLOWED/VENDOR_NOT_ALLOWED/MODEL_NOT_ALLOWED/MODEL_UNKNOWN 必须已删除",
        )
    }

    @Test
    @DisplayName("★★ 设备档案里**没有**厂商/型号（t80 删除）：有锚就能连，锚缺就拒 —— 判据只剩这两样")
    fun `档案只剩 id 与连接信息`() {
        val registry = DeviceRegistry.of(listOf(profile()))
        assertTrue(registry.decide("ocs-1", env::get) is ConnectDecision.Allowed, "有锚就该允许")
        // 反向对照：摘掉锚 ⇒ 立刻回到拒绝（fail-closed 没有被这次删除带走）
        val noAnchor = DeviceRegistry.of(listOf(profile(hostKey = null)))
        assertEquals(
            RefusalReason.HOST_KEY_UNCONFIGURED,
            (noAnchor.decide("ocs-1", env::get) as ConnectDecision.Refused).reason,
        )
    }

    @Test
    @DisplayName("★★ 源码级守卫：设备数据形状里**一行** vendor/model 都不该再有（删就要删干净）")
    fun `设备数据形状里没有厂商型号`() {
        val root = Path.of("src/main/kotlin/com/oecm/host/device")
        val offenders =
            Files.walk(root).use { s ->
                s
                    .filter { it.toString().endsWith(".kt") }
                    .flatMap { f -> Files.readAllLines(f).stream().map { "${f.fileName}:${it.trim()}" } }
                    .filter { line ->
                        // 只看**代码行**：注释里允许提"我们删掉了厂商型号"（否则解释不清为什么没有它们）
                        !line.startsWith("//") &&
                            !line.startsWith("*") &&
                            !line.startsWith("/*") &&
                            Regex(
                                "\\b(vendor|model)\\b",
                                RegexOption.IGNORE_CASE,
                            ).containsMatchIn(line.substringAfter(':'))
                    }.toList()
            }
        assertTrue(offenders.isEmpty(), "设备数据形状里不该有 vendor/model 了：$offenders")
    }

    @Test
    @DisplayName("★★ 字段形状守卫：设备档案的**构造参数恰好是那五个**（想加回厂商/型号会当场红）")
    fun `设备档案的字段形状固定`() {
        // ⚠️ 不用 `javaClass.declaredConstructors.parameters`：Kotlin 默认**不保留参数名**
        //    （会读成 arg0..arg4 ⇒ 测试自己成了摆设）。故按源文本断言（与"删干净"那条守卫同一手法）。
        val src = Files.readString(Path.of("src/main/kotlin/com/oecm/host/device/DeviceProfile.kt"))
        val head = src.substringAfter("data class DeviceProfile(").substringBefore(") {")
        val names = Regex("val (\\w+):").findAll(head).map { it.groupValues[1] }.toList()
        assertEquals(
            listOf("id", "host", "port", "credential", "hostKey"),
            names,
            "设备档案只该有 id + 连接信息（t80 删掉了厂商/型号；这条守卫防它被「顺手」加回来）",
        )
    }

    @Test
    @DisplayName("★ 空档案表 ⇒ 任何 id 都 UNKNOWN_DEVICE（fail-closed 仍在，只是入口换成「加设备」）")
    fun `空表拒绝一切`() {
        val empty = DeviceRegistry.of(emptyList())
        val refused = empty.decide("ocs-1", env::get) as ConnectDecision.Refused
        assertEquals(
            RefusalReason.UNKNOWN_DEVICE,
            refused.reason,
            "删掉白名单不等于全放行：没有任何在册设备时，一切目标都必须连不上",
        )
    }

    @Test
    @DisplayName("★★ 源码级：main 里不再有白名单那一层的任何**代码**痕迹（删干净，不是「放着不用」）")
    fun `白名单层已删净`() {
        val root =
            generateSequence(
                java.nio.file.Path
                    .of("")
                    .toAbsolutePath(),
            ) { it.parent }
                .first {
                    java.nio.file.Files
                        .isRegularFile(it.resolve("settings.gradle.kts"))
                }
        val banned =
            listOf(
                "DeviceWhitelist",
                "AdmissionDecision",
                "AdmissionRequest",
                "IP_NOT_ALLOWED",
                "VENDOR_NOT_ALLOWED",
                "MODEL_NOT_ALLOWED",
                "MODEL_UNKNOWN",
            )
        val hits =
            java.nio.file.Files.walk(root.resolve("host/src/main")).use { stream ->
                stream
                    .filter { it.toString().endsWith(".kt") }
                    .flatMap { f ->
                        // ⚠️ 只看**代码行**（注释里点名「已删除的原因」是有意为之的说明，不算痕迹）
                        java.nio.file.Files
                            .readAllLines(f)
                            .withIndex()
                            .filter { (_, line) ->
                                val t = line.trim()
                                !t.startsWith("//") && !t.startsWith("*") && !t.startsWith("/*")
                            }.filter { (_, line) -> banned.any { b -> line.contains(b) } }
                            .map { (i, line) -> "${root.relativize(f)}:${i + 1}  ${line.trim()}" }
                            .stream()
                    }.toList()
            }
        assertTrue(hits.isEmpty(), "白名单那一层必须删干净（代码里不得再有它的名字）：$hits")
    }

    @Test
    @DisplayName("★ 删除白名单后 host 名可以是域名（过去白名单要求字面 IPv4）——反向对照：未登记仍是 UNKNOWN_DEVICE")
    fun `域名亦可纳管`() {
        // ⚠️ 凭据走 `Env` 通路时，环境变量名由 host 派生 ⇒ 这里把域名对应的名字一起给上
        //    （否则会先撞 CREDENTIAL_UNAVAILABLE，测不到"域名不再被准入挡下"这件事）。
        val domain = "oxc-1.example.internal"
        val domainEnv =
            mapOf(
                "OECM_DEVICE_OXC_1_EXAMPLE_INTERNAL_USERNAME" to "netops",
                "OECM_DEVICE_OXC_1_EXAMPLE_INTERNAL_PASSWORD" to "s3cret",
            )
        val registry = DeviceRegistry.of(listOf(profile(host = domain)))
        assertTrue(
            registry.decide("ocs-1", domainEnv::get) is ConnectDecision.Allowed,
            "准入不再吃 IP 段 ⇒ 字面 IPv4 这条隐含要求随之消失（证书/审计仍建议写 IP）",
        )
        // 反向对照：表里没有的 id 仍然是 UNKNOWN_DEVICE
        assertEquals(
            RefusalReason.UNKNOWN_DEVICE,
            (registry.decide("nope", env::get) as ConnectDecision.Refused).reason,
        )
    }
}
