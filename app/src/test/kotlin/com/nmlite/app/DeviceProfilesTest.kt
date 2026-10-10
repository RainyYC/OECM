/*
 * NMLite — app
 * 设备档案加载与准入判定的测试（R13 的 `devices.*` 布局）
 *
 * ⚠️ 【三条语义各一条用例，缺一条就等于没钉住】
 *   1. 正常档案 → 允许建连
 *   2. **缺型号 → 拒绝**（§11.2-B4：整机型号真机从未见过，这是**当前正常状态**，
 *      表现为连不上是预期行为，不是缺陷）
 *   3. **缺信任锚（逐台与全局都没有）→ 拒绝**（fail-closed，不退回"不校验对端"）
 *
 * ⚠️ 路径一律用**正斜杠**（[asPropsValue]）：properties 把 `\` 当转义引导符，
 *    Windows 路径直接拼进去会被改坏（本仓已在 Windows 上实测过）。故本文件里
 *    凡是要落进 properties 文本的临时路径，都走那个 helper。
 */
package com.nmlite.app

import com.nmlite.host.device.ConnectDecision
import com.nmlite.host.device.CredentialRef
import com.nmlite.host.device.DeviceRegistry
import com.nmlite.host.security.CredentialStore
import com.nmlite.host.security.DeviceCredential
import com.nmlite.host.security.Secret
import com.nmlite.host.whitelist.DeviceWhitelist
import com.nmlite.southbound.transport.netconf.HostKeyPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

class DeviceProfilesTest {

    private val tempDirs = ArrayList<Path>()
    @AfterEach
    fun cleanup() {
        // 凭据库是**进程级**的：用例之间必须清干净，否则会互相污染（顺序依赖）。
        runCatching { CredentialStore.clear() }
        tempDirs.forEach { d ->
            runCatching {
                Files.walk(d).use { s ->
                    s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
                }
            }
        }
        tempDirs.clear()
    }

    private fun tempPath(name: String): Path =
        Files.createTempDirectory("nmlite-profiles-").also { tempDirs.add(it) }.resolve(name)

    /** 把档案"注册"成可用的凭据（走真 CredentialStore，不 mock：§9.2 的通路要真跑）。 */
    private fun provideCredential(key: String) {
        CredentialStore.store(DeviceCredential(key, "admin", Secret.of("secret".toCharArray())))
    }

    private val globalKnownHosts: HostKeyConfig
        get() = HostKeyConfig(knownHostsPath = tempPath("global_known_hosts").toAbsolutePath().toString())

    private val permissiveWhitelist: DeviceWhitelist
        get() = DeviceWhitelist.of(listOf("127.0.0.0/8", "10.0.0.0/8"), mapOf("Huawei" to listOf("TKP1OM256")))

    // ========================================================================
    // 1. 解析：正常档案
    // ========================================================================
    @Test
    fun `正常档案：字段解析正确，逐台信任锚覆盖全局`() {
        provideCredential("port1")
        val perDevice = tempPath("device_known_hosts").toAbsolutePath().toString()
        val props = mapOf(
            "devices.PORT1.host" to "10.1.2.3",
            "devices.PORT1.port" to "830",
            "devices.PORT1.vendor" to "Huawei",
            "devices.PORT1.model" to "TKP1OM256",
            "devices.PORT1.credential.storeKey" to "port1",
            "devices.PORT1.hostKey.knownHosts" to perDevice,
        )
        val profiles = DeviceProfiles.parse(props, globalKnownHosts)

        assertEquals(1, profiles.size)
        val p = profiles.single()
        assertEquals("PORT1", p.id)
        assertEquals("10.1.2.3", p.host)
        assertEquals(830, p.port)
        assertEquals("Huawei", p.vendor)
        assertEquals("TKP1OM256", p.model)
        assertEquals(CredentialRef.Store("port1"), p.credential)
        // ★ 逐台覆盖全局
        assertTrue(p.hostKey is HostKeyPolicy.KnownHosts)
        assertEquals(perDevice, (p.hostKey as HostKeyPolicy.KnownHosts).path.toString())

        // 准入：三要素齐 + 信任锚有 + 凭据可取 ⇒ 允许
        val decision = DeviceRegistry.of(profiles, permissiveWhitelist).decide("PORT1")
        assertTrue(decision is ConnectDecision.Allowed, "正常档案应允许建连，实际=$decision")
    }

    @Test
    fun `未逐台配置信任锚时回落到全局配置`() {
        provideCredential("port1")
        val global = globalKnownHosts
        val profiles = DeviceProfiles.parse(
            mapOf(
                "devices.PORT1.host" to "10.1.2.3",
                "devices.PORT1.vendor" to "Huawei",
                "devices.PORT1.model" to "TKP1OM256",
                "devices.PORT1.credential.storeKey" to "port1",
            ),
            global,
        )
        val policy = profiles.single().hostKey
        assertTrue(policy is HostKeyPolicy.KnownHosts)
        assertEquals(global.knownHostsPath, (policy as HostKeyPolicy.KnownHosts).path.toString())
    }

    @Test
    fun `清单里的未知字段直接拒绝——拼错的键不该静默失效`() {
        provideCredential("port1")
        val e = assertThrows(ConfigException::class.java) {
            DeviceProfiles.parse(
                mapOf(
                    "devices.PORT1.host" to "10.1.2.3",
                    "devices.PORT1.credential.storeKey" to "port1",
                    "devices.PORT1.vandor" to "Huawei", // 拼错
                ),
                globalKnownHosts,
            )
        }
        assertTrue(e.message!!.contains("vandor"), e.message!!)
        assertTrue(e.message!!.contains("vendor"), "报错要列出允许的字段：${e.message}")
    }

    @Test
    fun `凭据两种形态互斥，且必须给一个`() {
        val both = assertThrows(ConfigException::class.java) {
            DeviceProfiles.parse(
                mapOf(
                    "devices.A.host" to "10.1.2.3",
                    "devices.A.credential.storeKey" to "k",
                    "devices.A.credential.env" to "10.1.2.3",
                ),
                globalKnownHosts,
            )
        }
        assertTrue(both.message!!.contains("唯一"), both.message!!)

        val none = assertThrows(ConfigException::class.java) {
            DeviceProfiles.parse(mapOf("devices.A.host" to "10.1.2.3"), globalKnownHosts)
        }
        assertTrue(none.message!!.contains("凭据"), none.message!!)
    }

    @Test
    fun `同一设备给多个信任锚载体时拒绝——信任决定不能含糊`() {
        val e = assertThrows(ConfigException::class.java) {
            DeviceProfiles.parse(
                mapOf(
                    "devices.A.host" to "10.1.2.3",
                    "devices.A.credential.storeKey" to "k",
                    "devices.A.hostKey.knownHosts" to "/x/known_hosts",
                    "devices.A.hostKey.fingerprints" to "SHA256:abc",
                ),
                globalKnownHosts,
            )
        }
        assertTrue(e.message!!.contains("互斥"), e.message!!)
    }

    // ========================================================================
    // 2. ★ 缺型号 ⇒ 拒绝（§11.2-B4 的当前正常状态）
    // ========================================================================
    @Test
    fun `★ 缺型号的档案被拒接入——这是 §11_2-B4 的当前正常状态，不是缺陷`() {
        provideCredential("port1")
        val profiles = DeviceProfiles.parse(
            mapOf(
                "devices.PORT1.host" to "10.1.2.3",
                // ⚠️ 刻意不给 model：整机型号真机从未见过（§11.2-B4）
                "devices.PORT1.vendor" to "Huawei",
                "devices.PORT1.credential.storeKey" to "port1",
                "devices.PORT1.hostKey.knownHosts" to "/etc/nmlite/known_hosts",
            ),
            globalKnownHosts,
        )
        assertNull(profiles.single().model, "缺省型号必须解析成'未知'，而不是空串凑合")

        val decision = DeviceRegistry.of(profiles, permissiveWhitelist).decide("PORT1")
        assertTrue(decision is ConnectDecision.Refused, "缺型号必须拒绝接入，实际=$decision")
        val refused = decision as ConnectDecision.Refused
        assertEquals(com.nmlite.host.device.RefusalReason.MODEL_UNKNOWN, refused.reason)
        assertTrue(refused.detail.contains("B4"), "原因要指向 §11.2-B4：${refused.detail}")
        assertTrue(refused.fixHint.contains("整机型号"), refused.fixHint)
    }

    // ========================================================================
    // 3. ★ 缺信任锚 ⇒ 拒绝（逐台与全局都没有）
    // ========================================================================
    @Test
    fun `★ 逐台与全局都没有信任锚时被拒接入——不退回不校验对端`() {
        provideCredential("port1")
        val profiles = DeviceProfiles.parse(
            mapOf(
                "devices.PORT1.host" to "10.1.2.3",
                "devices.PORT1.vendor" to "Huawei",
                "devices.PORT1.model" to "TKP1OM256",
                "devices.PORT1.credential.storeKey" to "port1",
            ),
            // 全局也**没有**配置任何信任锚
            HostKeyConfig(),
        )
        assertNull(profiles.single().hostKey, "两者都没有 ⇒ 档案里 hostKey 必须为 null")

        val decision = DeviceRegistry.of(profiles, permissiveWhitelist).decide("PORT1")
        assertTrue(decision is ConnectDecision.Refused, "缺信任锚必须拒绝接入，实际=$decision")
        val refused = decision as ConnectDecision.Refused
        assertEquals(com.nmlite.host.device.RefusalReason.HOST_KEY_UNCONFIGURED, refused.reason)
        assertTrue(refused.fixHint.contains("known_hosts"), refused.fixHint)
        assertFalse(refused.fixHint.contains("InsecureAcceptAny"), "不得把'不校验'当成修法：${refused.fixHint}")
    }

    // ========================================================================
    // 4. 配置加载器的接线（§9.2 的凭据键防线 + R13 的引用键豁免）
    // ========================================================================
    @Test
    fun `§9_2 防线：凭据键仍被拒，但 R13 的引用键被放行`() {
        // 引用键（R13 定稿布局）：必须能加载
        val ok = AppConfigLoader.load(
            propertiesText = """
                plugins.dir=${tempPath("plugins").asPropsValue()}
                devices.PORT1.host=10.1.2.3
                devices.PORT1.credential.storeKey=port1
                devices.PORT1.hostKey.knownHosts=/etc/nmlite/known_hosts
            """.trimIndent() + "\n",
            baseDir = tempPath("base"),
        )
        assertEquals(listOf("PORT1"), ok.devices.map { it.id })

        // 真正的凭据键：仍被拒（口子只开给"引用"）
        val e = assertThrows(ConfigException::class.java) {
            AppConfigLoader.load(
                propertiesText = """
                    devices.PORT1.host=10.1.2.3
                    devices.PORT1.credential.password=hunter2
                """.trimIndent() + "\n",
                baseDir = tempPath("base2"),
            )
        }
        assertTrue(e.message!!.contains("凭据"), e.message!!)
    }

    // ========================================================================
    // 5. ★ §9.2 的第二道：豁免键的**值**校验（防"口令落进 storeKey"）
    // ========================================================================
    @Test
    fun `正常的 storeKey 引用值通过`() {
        val cfg = AppConfigLoader.load(
            propertiesText = """
                devices.PORT1.host=10.1.2.3
                devices.PORT1.credential.storeKey=port1-ocs_a.b
            """.trimIndent() + "\n",
            baseDir = tempPath("v-ok"),
        )
        assertEquals(CredentialRef.Store("port1-ocs_a.b"), cfg.devices.single().credential)
    }

    @Test
    fun `★ 形似口令的值被硬拒绝（§9_2 不能被键名豁免绕过）`() {
        // ⚠️ 这条用例存在的理由：防线按键名判，而豁免只说了"这两个键名可以"。
        //    若不校验值，口令可以正大光明地写进 credential.storeKey —— §9.2 被绕过而防线看起来还在。
        val secretInStoreKey = "MyP@ssw0rd"
        val e = assertThrows(ConfigException::class.java) {
            AppConfigLoader.load(
                propertiesText = """
                    devices.PORT1.host=10.1.2.3
                    devices.PORT1.credential.storeKey=$secretInStoreKey
                """.trimIndent() + "\n",
                baseDir = tempPath("v-bad"),
            )
        }
        assertTrue(e.message!!.contains("credential.storeKey"), e.message!!)
        assertTrue(e.message!!.contains("§9.2"), "要说清违反了哪条：${e.message}")
        assertTrue(e.message!!.contains("环境变量"), "要给出正确做法：${e.message}")
        // ★ 硬拒绝而不是警告：抛出异常即"起不来"，没有"警告后照旧生效"的中间态。
        // ★ 且**不得回显该值**：它很可能就是口令本身，回显等于又漏一遍。
        assertFalse(e.message!!.contains(secretInStoreKey), "报错不得回显可能是口令的值：${e.message}")
    }

    @Test
    fun `env 形式允许 IPv6 地址（冒号不是口令特征，是设备地址的组成部分）`() {
        // ⚠️ 这条是防止"为了安全而误杀功能"：IPv6 没有冒号就写不出来，
        //    而 CredentialStore.envKey 明确把 ':' 映射成 '_'（说明该约定本就预期冒号）。
        val cfg = AppConfigLoader.load(
            propertiesText = """
                devices.PORT1.host=10.1.2.3
                devices.PORT1.credential.env=fe80::1
            """.trimIndent() + "\n",
            baseDir = tempPath("v-v6"),
        )
        assertEquals(CredentialRef.Env("fe80::1"), cfg.devices.single().credential)
    }

    @Test
    fun `storeKey 里的空格或路径形状也被拒（引用标识符不接受它们）`() {
        // ⚠️ 第三个刻意不用带反斜杠的值：`\x` 会被 Properties.load 当成未知转义**静默吃掉**
        //    （这正是 Path.asPropsValue 存在的原因）→ 值变成 `keyx` 反而合法，测不到想测的东西。
        listOf("my key", "../etc/passwd", "key:colon").forEach { bad ->
            val e = assertThrows(ConfigException::class.java) {
                AppConfigLoader.load(
                    propertiesText = "devices.P1.host=10.1.2.3\ndevices.P1.credential.storeKey=$bad\n",
                    baseDir = tempPath("v-bad2"),
                )
            }
            assertTrue(e.message!!.contains("credential.storeKey"), "值 '$bad'：${e.message}")
            assertFalse(e.message!!.contains(bad), "不得回显该值：${e.message}")
        }
    }

    @Test
    fun `判据配置路径可从配置读到（没有它 check run 拒绝执行）`() {
        val checks = tempPath("checks.yaml")
        Files.write(checks, "version: 1\nchecks: []\n".toByteArray())
        val cfg = AppConfigLoader.load(
            propertiesText = "nmlite.checks.config=${checks.asPropsValue()}\n",
            baseDir = tempPath("base3"),
        )
        assertEquals(checks, cfg.checksConfigPath)
    }
}
