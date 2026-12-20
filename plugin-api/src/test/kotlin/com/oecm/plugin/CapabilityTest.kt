package com.oecm.plugin

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * 能力与版本语义测试（§6.2 的能力注册表是核心五项之一）。
 *
 * ⚠️ 这组测试的重点不是"函数返回对不对"，而是【版本兼容语义必须精确】——
 *    它错了不会崩溃，只会让插件在错误的时候被判为可用或不可用：
 *      - 判宽了 → 插件在 SPI 不兼容时被加载，运行期抛 NoSuchMethodError
 *      - 判严了 → 补丁版升级就被拒绝，热插拔的收益被吃掉
 */
class CapabilityTest {
    @Nested
    @DisplayName("Version 解析")
    inner class VersionParsing {
        @Test
        fun `parses major minor patch`() {
            val v = Version.parse("1.2.3")
            assertEquals(1, v.major)
            assertEquals(2, v.minor)
            assertEquals(3, v.patch)
            assertEquals("1.2.3", v.toString())
        }

        @Test
        @DisplayName("拒绝非三段式 —— 避免 '1.2' / 'v1.2.3' 这类半合法写法混入")
        fun `rejects malformed versions`() {
            for (bad in listOf("1.2", "1", "v1.2.3", "1.2.3.4", "1.2.x", "", "1.2.3-alpha", "1.2.3+build")) {
                assertFalse(Version.isValid(bad), "不应接受：$bad")
                assertNull(Version.parseOrNull(bad), "parseOrNull 应对 $bad 返回 null")
            }
        }

        @Test
        fun `compares by major then minor then patch`() {
            assertTrue(Version.parse("1.0.0") < Version.parse("1.0.1"))
            assertTrue(Version.parse("1.0.1") < Version.parse("1.1.0"))
            assertTrue(Version.parse("1.1.0") < Version.parse("2.0.0"))
            assertEquals(0, Version.parse("1.2.3").compareTo(Version.parse("1.2.3")))
        }
    }

    @Nested
    @DisplayName("Capability 构造与解析")
    inner class CapabilityConstruction {
        @Test
        fun `rejects blank name and malformed version`() {
            assertThrows { Capability("", "1.0.0") }
            assertThrows { Capability("  ", "1.0.0") }
            assertThrows { Capability("x", "1.0") }
        }

        @Test
        fun `toString is name at version`() {
            assertEquals("cross-management@1.0.0", Capability("cross-management", "1.0.0").toString())
        }

        @Test
        @DisplayName("parseOrNull 拒绝无 @ 或空段")
        fun `parseOrNull rejects malformed`() {
            assertNull(Capability.parseOrNull("no-at-sign"))
            assertNull(Capability.parseOrNull("@1.0.0"))
            assertNull(Capability.parseOrNull("name@"))
            assertNull(Capability.parseOrNull("name@bad"))
            assertEquals(
                Capability("cross-management", "1.0.0"),
                Capability.parseOrNull("cross-management@1.0.0"),
            )
        }
    }

    @Nested
    @DisplayName("版本兼容语义（最要紧的一组）")
    inner class CompatibilitySemantics {
        @Test
        @DisplayName("★ 主版本相同即满足：1.x 的消费方接受 1.0.0 / 1.9.9")
        fun `same major is satisfied`() {
            val req = CapabilityRequirement("cross-management", 1)
            assertTrue(req.isSatisfiedBy(Capability("cross-management", "1.0.0")))
            assertTrue(req.isSatisfiedBy(Capability("cross-management", "1.9.9")), "补丁/次版本升级不应被判为不兼容")
        }

        @Test
        @DisplayName("★ 主版本不同即不满足：非破坏性升级不该被拦住，但破坏性升级必须拦住")
        fun `different major is rejected`() {
            val req = CapabilityRequirement("cross-management", 1)
            assertFalse(req.isSatisfiedBy(Capability("cross-management", "2.0.0")))
            assertFalse(req.isSatisfiedBy(Capability("cross-management", "0.9.0")))
        }

        @Test
        @DisplayName("★ 能力名不同即不满足 —— 版本对得上但名字不同是两回事")
        fun `different name is rejected`() {
            val req = CapabilityRequirement("cross-management", 1)
            assertFalse(req.isSatisfiedBy(Capability("switch-access", "1.0.0")))
        }

        @Test
        @DisplayName("★ 需求必须表达范围而非确切版本 —— 否则出补丁版就要同步升级所有消费方")
        fun `requirement is a range not an exact version`() {
            val req = CapabilityRequirement.of("cross-management", "1.0.0")
            assertEquals(1, req.major)
            assertEquals("cross-management@1.x", req.toString())
            // 关键：要求 1.0.0 也必须接受 1.2.3（否则热插拔会被版本钉死）
            assertTrue(req.isSatisfiedBy(Capability("cross-management", "1.2.3")))
        }

        @Test
        fun `parseOrNull handles both x-suffix and full version`() {
            assertEquals(
                CapabilityRequirement("cross-management", 1),
                CapabilityRequirement.parseOrNull("cross-management@1.x"),
            )
            assertEquals(
                CapabilityRequirement("cross-management", 1),
                CapabilityRequirement.parseOrNull("cross-management@1.2.3"),
            )
            assertNull(CapabilityRequirement.parseOrNull("cross-management@x"))
            assertNull(CapabilityRequirement.parseOrNull("no-at"))
        }
    }

    @Nested
    @DisplayName("PluginDescriptor 校验")
    inner class DescriptorValidation {
        @Test
        fun `rejects blank id and malformed spiVersion`() {
            assertThrows { PluginDescriptor("", "1.0.0") }
            assertThrows { PluginDescriptor("x", "1.0") }
        }

        @Test
        @DisplayName("★ 拒绝重复声明同名能力 —— 否则注册表无法裁决谁提供它")
        fun `rejects duplicate capability names`() {
            assertThrows {
                PluginDescriptor(
                    id = "dup-provides",
                    spiVersion = "1.0.0",
                    provides =
                        listOf(
                            Capability("cross-management", "1.0.0"),
                            Capability("cross-management", "2.0.0"),
                        ),
                )
            }
            assertThrows {
                PluginDescriptor(
                    id = "dup-requires",
                    spiVersion = "1.0.0",
                    requires =
                        listOf(
                            CapabilityRequirement("cross-management", 1),
                            CapabilityRequirement("cross-management", 2),
                        ),
                )
            }
        }

        @Test
        fun `accepts multiple distinct capabilities`() {
            val d =
                PluginDescriptor(
                    id = "multi",
                    spiVersion = "1.0.0",
                    provides = listOf(Capability("cross-management", "1.0.0"), Capability("switch-access", "1.0.0")),
                    requires = listOf(CapabilityRequirement("device-driver", 1)),
                )
            assertEquals(2, d.provides.size)
            assertEquals(1, d.requires.size)
        }
    }

    @Nested
    @DisplayName("PluginStatus 必须带原因")
    inner class StatusRequiresReason {
        @Test
        @DisplayName("★ BLOCKED / DISABLED 必须附原因 —— 否则运维分不清'该等'还是'该修'")
        fun `blocked and disabled require a reason`() {
            assertThrows { PluginStatus("p", PluginState.BLOCKED) }
            assertThrows { PluginStatus("p", PluginState.DISABLED) }
            // 带原因则合法
            assertNotNull(PluginStatus("p", PluginState.BLOCKED, "缺少 cross-management@1.x").reason)
            assertNotNull(PluginStatus("p", PluginState.DISABLED, "spiVersion 2.0.0 与核心 1.0.0 不兼容").reason)
        }

        @Test
        @DisplayName("其它状态不需要原因")
        fun `other states need no reason`() {
            assertNull(PluginStatus("p", PluginState.STARTED).reason)
            assertNull(PluginStatus("p", PluginState.LOADED).reason)
        }
    }

    private fun assertThrows(block: () -> Unit) {
        try {
            block()
            throw AssertionError("期望抛 IllegalArgumentException，但未抛出")
        } catch (_: IllegalArgumentException) {
            // 预期
        }
    }
}

/**
 * SPI 契约测试：确认 §6.2 的红线在【类型层面】成立。
 *
 * ⚠️ 这组测试的价值在于：它是把文档里的"不得如何"变成编译/断言约束的形式。
 *    如果哪天有人把 `getExistingCross` 挪进 `DeviceDriver`，这里的断言会红。
 */
class SpiContractTest {
    /**
     * 取方法名（去掉 Kotlin 对 suspend 函数加的后缀）。
     *
     * ⚠️ 为什么需要这一步：Kotlin 的 `suspend fun foo()` 在字节码里
     *    名字是 `foo-<hash>`（因为返回类型里带了 Continuation 参数）。
     *    直接按 `"foo"` 精确匹配会【永远匹配不上】——
     *    这会让"断言方法存在"的测试静默变成恒假，是个容易自欺的坑。
     */
    private fun methodNames(cls: Class<*>): Set<String> =
        cls.declaredMethods.map { it.name.substringBefore('-') }.toSet()

    @Test
    @DisplayName("★ CrossService 是【独立】能力接口，不是 DeviceDriver / SouthboundProvider 的方法")
    fun `cross service is standalone`() {
        val crossMethods = methodNames(CrossService::class.java)
        for (m in listOf("getExistingCross", "addCrosses", "deleteCrosses", "getOxcLinkStates")) {
            assertTrue(crossMethods.contains(m), "CrossService 应有方法 $m，实际=${crossMethods.sorted()}")
        }

        // 红线：这些方法【不得】出现在 DeviceDriver / SouthboundProvider 上
        for (iface in listOf(DeviceDriver::class.java, SouthboundProvider::class.java)) {
            val leaked = methodNames(iface) intersect crossMethods
            assertTrue(
                leaked.isEmpty(),
                "${iface.simpleName} 不得出现交叉方法（§6.2）：$leaked。" +
                    "把它放驱动接口会让每台设备的驱动（含普通交换机）都要实现 OXC 专用方法",
            )
        }
    }

    /** 疑似凭据的关键词（同时用于类型名与参数名）。 */
    private val credentialWords = listOf("credential", "password", "passwd", "secret", "token", "apikey", "api_key")

    @Test
    @DisplayName("★ DeviceDriver 签名里不得出现凭据【类型】—— 插件结构上不得持有凭据")
    fun `device driver has no credential type in signature`() {
        // ⚠️ 本条【刻意只查类型名，不查参数名】。原因（踩过）：
        //    1. Kotlin 字节码默认不含参数名（是 arg0/arg1/arg2），查参数名的循环是空转；
        //       `javaParameters` 在 KGP 2.1.0 的 KotlinCompile 上不可用。
        //    2. 更根本：靠关键词匹配参数名是坏判据 —— 把 credential 改名成 cred/pwd
        //       就绕过了。**能被改名绕过的防线不是防线。**
        //
        //    真正的结构性保证见下一条断言：plugin-api 里根本没有凭据类型可用。
        for (m in DeviceDriver::class.java.declaredMethods) {
            val simpleName = m.name.substringBefore('-')
            for (t in m.parameterTypes) {
                val typeName = t.name.lowercase()
                assertFalse(
                    credentialWords.any { typeName.contains(it) },
                    "DeviceDriver.$simpleName 的参数类型 ${t.name} 疑似凭据。" +
                        "§6.2：凭据只在核心解析，插件在类型层面不得拿到",
                )
            }
            assertFalse(
                credentialWords.any {
                    m.returnType.name
                        .lowercase()
                        .contains(it)
                },
                "DeviceDriver.$simpleName 不得返回凭据",
            )
        }
    }

    @Test
    @DisplayName("★ CoreContext 不得暴露裸 Executor —— 泄漏防线在 API 层面（§6.3）")
    fun `core context exposes no raw executor`() {
        val forbidden =
            setOf(
                "java.util.concurrent.ExecutorService",
                "java.util.concurrent.ScheduledExecutorService",
                "java.util.concurrent.Executor",
                "java.util.concurrent.ThreadPoolExecutor",
            )
        for (m in CoreContext::class.java.declaredMethods) {
            assertFalse(
                m.returnType.name in forbidden,
                "CoreContext.${m.name} 暴露了裸执行器 ${m.returnType.name}。" +
                    "§6.3：插件拿不到裸 Executors，只能经受管工厂（onStop 时核心强制回收）",
            )
        }
    }

    @Test
    @DisplayName("★ CheckContext 不得提供任何发 RPC 的能力（§15 红线 1）")
    fun `check context cannot issue rpc`() {
        val names = CheckContext::class.java.declaredMethods.map { it.name.lowercase() }
        for (n in names) {
            assertFalse(
                n.contains("rpc") || n.contains("send") || n.contains("transport") || n.contains("execute"),
                "CheckContext.$n 疑似提供了发 RPC 的能力。" +
                    "§15 红线 1：检查项不得自行发起 NETCONF 请求，一次全量 get 由核心注入",
            )
        }
    }

    @Test
    @DisplayName("能力常量与能力接口一致，避免各处硬编码字符串")
    fun `capability constants are consistent`() {
        assertEquals("cross-management", CrossService.CAPABILITY_NAME)
        assertEquals(1, CrossService.requirement.major)
        assertTrue(CrossService.requirement.isSatisfiedBy(CrossService.capability))

        assertEquals("switch-access", SwitchService.CAPABILITY_NAME)
        assertTrue(SwitchService.requirement.isSatisfiedBy(SwitchService.capability))
    }

    @Test
    @DisplayName("★★ 结构性保证：plugin-api 里【不存在】凭据类型 —— 插件想持有也拿不到类型")
    fun `no credential type exists in the spi surface`() {
        // ⚠️ 这才是 §6.2「插件【结构上】不得持有连接与凭据」的可验证形式。
        //    签名关键词检查可以被改名绕过；"类型不存在"绕不过去 ——
        //    插件作者最多只能退化成 String，而裸 String 出现在签名里是可审查的。
        val pluginApiClasses =
            listOf(
                Plugin::class.java,
                CoreContext::class.java,
                AuditSink::class.java,
                PluginConfig::class.java,
                ManagedExecutor::class.java,
                DeviceDriver::class.java,
                CheckItem::class.java,
                SouthboundProvider::class.java,
                CrossService::class.java,
                SwitchService::class.java,
                CrossService::class.java,
                DeviceDriver::class.java,
            ).map { it.name }.toSet()

        // 断言：这些接口的任何方法签名里，都不出现名字像凭据/连接的类型
        for (cls in pluginApiClasses.map { Class.forName(it) }) {
            val sigTypes =
                buildList {
                    for (m in cls.declaredMethods) {
                        addAll(m.parameterTypes.map { it.name })
                        add(m.returnType.name)
                    }
                }
            val suspicious =
                sigTypes.filter { t ->
                    val n = t.lowercase()
                    credentialWords.any { n.contains(it) } ||
                        n.endsWith(".connection") ||
                        n.endsWith(".session") ||
                        n.endsWith(".socket")
                }
            assertTrue(
                suspicious.isEmpty(),
                "${cls.simpleName} 的签名里出现疑似凭据/连接类型：$suspicious。" +
                    "§6.2：插件结构上不得持有连接与凭据 —— 经由 DeviceRef（不透明引用）访问设备",
            )
        }
    }

    @Test
    @DisplayName("★ DeviceRef 必须是不透明引用 —— 只有 id，不含地址/凭据")
    fun `device ref is opaque`() {
        val cls = Class.forName("com.oecm.southbound.model.DeviceRef")
        val props = cls.declaredFields.map { it.name.lowercase() }
        assertTrue(
            props.isNotEmpty(),
            "DeviceRef 应有字段，实际=$props",
        )
        // 只有 opaqueId 这类标识；不得出现 ip / host / address / user / password
        for (bad in listOf("ip", "host", "address", "user", "password", "credential")) {
            assertFalse(
                props.any { it == bad || it == "\${bad}value" },
                "DeviceRef 含字段 '$bad' —— 它必须只持不透明 id，凭据由核心解析（§6.2）",
            )
        }
    }

    @Test
    @DisplayName("★★ §6.3 三类受管资源必须齐全 —— 缺一类就有一条泄漏路径")
    fun `core context exposes all three managed resource kinds`() {
        // ⚠️ 这条断言的由来：初版 CoreContext 只实现了 executor 工厂，
        //    漏了 §6.3 明确要求的"受管 WatchService"与"受管会话"。
        //    而 §6.3 的原话是"真正泄漏的是线程与监听器，不是类本身"——
        //    WatchService 与 Session 各自持线程/连接，正是最容易泄漏的两类。
        //    故这里把"三类齐全"钉成契约，防止将来重构时又少一类。
        val methods =
            CoreContext::class.java.declaredMethods
                .map { it.name.substringBefore('-') }
                .toSet()
        assertTrue(methods.contains("newExecutor"), "缺受管 executor 工厂，实际方法=$methods")
        assertTrue(methods.contains("newWatchService"), "缺受管 WatchService 工厂（§6.3），实际方法=$methods")
        assertTrue(methods.contains("acquireSession"), "缺受管会话工厂（§6.3），实际方法=$methods")

        // 且三类资源都必须实现 ManagedResource（否则核心无法在 onStop 时统一回收）
        for (res in listOf(ManagedExecutor::class.java, ManagedWatchService::class.java, ManagedSession::class.java)) {
            assertTrue(
                ManagedResource::class.java.isAssignableFrom(res),
                "${res.simpleName} 必须实现 ManagedResource —— 否则核心无法在 onStop 时强制回收它",
            )
        }
    }

    @Test
    @DisplayName("★ 受管资源【不得】暴露底层原语 —— 否则插件可绕过核心的生命周期管理")
    fun `managed resources do not leak raw primitives`() {
        // 这些底层类型一旦出现在受管资源的公开签名里，插件就能拿到并自行控制生命周期，
        // onStop 时的强制回收就失效了。
        val forbidden =
            setOf(
                "java.util.concurrent.ExecutorService",
                "java.util.concurrent.ScheduledExecutorService",
                "java.util.concurrent.Executor",
                "java.nio.file.WatchService",
                "java.net.Socket",
                "java.nio.channels.Channel",
            )
        val toCheck =
            listOf(
                ManagedExecutor::class.java,
                ManagedWatchService::class.java,
                ManagedSession::class.java,
                ManagedTask::class.java,
                ManagedWatch::class.java,
            )
        for (cls in toCheck) {
            for (m in cls.declaredMethods) {
                assertFalse(
                    m.returnType.name in forbidden,
                    "${cls.simpleName}.${m.name.substringBefore('-')} 返回了底层原语 ${m.returnType.name}。" +
                        "受管资源只能暴露【受管】能力，不能把底层对象交出去",
                )
                for (pt in m.parameterTypes) {
                    assertFalse(
                        pt.name in forbidden,
                        "${cls.simpleName}.${m.name.substringBefore('-')} 接受底层原语 ${pt.name}",
                    )
                }
            }
        }
    }
}
