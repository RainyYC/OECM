/*
 * OECM — 假插件的【期望契约表】
 *
 * ⚠️ 这张表存在的唯一理由是：让"假插件声称自己是什么"与
 *    "测试期望它是什么"来自【同一处】，而不是各写一遍。
 *
 *    若加载器的测试自己抄一份期望值（"fake-provider 应该提供
 *    cross-management@1.0.0"），那么当假插件源码被改动时，
 *    两处会不一致，而测试会以"加载器算错了版本"的形式失败——
 *    排查方向指向加载器（错误的方向），实际原因是载体改了。
 *
 *    故：契约表是唯一事实源；加载器的测试从这里读期望值。
 *    本表由 SelfCheckTest 用【真的 ServiceLoader 加载结果】逐条核对，
 *    确保它不是一份"我们以为如此"的文档。
 */
package com.oecm.plugin.loader.test

import com.oecm.plugin.Capability
import com.oecm.plugin.CapabilityRequirement
import com.oecm.plugin.CrossService

/** 一个假插件的期望声明。 */
data class FakePluginSpec(
    /** 目录名 / jar 基础名。 */
    val name: String,
    /** 期望的描述符 id。 */
    val id: String,
    /** 期望的 spiVersion。 */
    val spiVersion: String,
    /** 期望提供的能力。 */
    val provides: List<Capability> = emptyList(),
    /** 期望依赖的能力。 */
    val requires: List<CapabilityRequirement> = emptyList(),
    /**
     * 刻意的坏法；好插件为 null。
     *
     * ⚠️ 与 [BrokenKind] 保持一致由 SelfCheckTest 断言，
     *    不允许两处各自定义（那正是本表要防的问题）。
     */
    val broken: BrokenKind? = null,
    /** 本插件在测试里扮演的角色，供失败消息与文档使用。 */
    val role: String,
) {
    val isHealthy: Boolean get() = broken == null

    /** jar 文件名（打包器按此命名）。 */
    val jarName: String get() = "$name.jar"
}

/**
 * 全部假插件。
 *
 * ⚠️ 顺序即"依赖链"的声明顺序，但不承载语义——
 *    启动顺序必须由加载器按 requires 拓扑排序决定，而不是靠这里的排列。
 *    刻意不按拓扑序排列此表：若加载器偷懒按目录顺序启动，
 *    那么测试期望的顺序与目录顺序不同时才会暴露出来。
 */
object FakePluginSpecs {
    // ── 依赖链的能力名（与 Java 源码里的常量一致；这里给出 Kotlin 侧可引用的副本）──

    const val CHAIN_A_ID = "fake-chain-a"
    const val CHAIN_B_ID = "fake-chain-b"
    const val CHAIN_C_ID = "fake-chain-c"
    const val CHAIN_B_CAPABILITY = "chain-b-capability"
    const val CHAIN_C_CAPABILITY = "chain-c-capability"

    /** 依赖链的能力对象，供加载器测试直接取用。 */
    val chainBCapability: Capability get() = Capability(CHAIN_B_CAPABILITY, "1.0.0")
    val chainCCapability: Capability get() = Capability(CHAIN_C_CAPABILITY, "1.0.0")
    val chainBRequirement: CapabilityRequirement get() = CapabilityRequirement(CHAIN_B_CAPABILITY, 1)
    val chainCRequirement: CapabilityRequirement get() = CapabilityRequirement(CHAIN_C_CAPABILITY, 1)

    /**
     * 全部插件。
     *
     * ⚠️ 能力名/版本一律取自 plugin-api 的 [CrossService] 常量，
     *    不写字符串字面量：写死的话，契约改名时假插件会"自己和自己一致"地
     *    继续通过，而真实插件早已不满足——这正是要防的那类静默失效。
     */
    val ALL: List<FakePluginSpec> =
        listOf(
            FakePluginSpec(
                name = "fake-simple",
                id = "fake-simple",
                spiVersion = "1.0.0",
                role = "最小插件：无能力无依赖，用来单独验证四个生命周期回调的顺序",
            ),
            FakePluginSpec(
                name = "fake-provider",
                id = "fake-provider",
                spiVersion = "1.0.0",
                provides = listOf(CrossService.capability),
                role = "能力提供方：cross-management@1.0.0",
            ),
            FakePluginSpec(
                name = "fake-consumer",
                id = "fake-consumer",
                spiVersion = "1.0.0",
                requires = listOf(CapabilityRequirement(CrossService.CAPABILITY_NAME, 1)),
                role = "依赖方：requires cross-management@1.x，应与 provider 一起启动",
            ),
            FakePluginSpec(
                name = "fake-consumer-v2",
                id = "fake-consumer-v2",
                spiVersion = "1.0.0",
                // ⚠️ 字面量 2 是刻意的：本插件的全部意义就是要求一个不存在的版本。
                //    从常量推导会让它随契约一起变成 1.x，于是测试永远等不到 BLOCKED，
                //    而且不会有人发现——名字与事实不符的载体是最坏的一类。
                requires = listOf(CapabilityRequirement(CrossService.CAPABILITY_NAME, 2)),
                role = "版本不匹配：requires cross-management@2.x → 期望 BLOCKED（不是 DISABLED）",
            ),
            FakePluginSpec(
                name = "fake-incompatible-spi",
                id = "fake-incompatible-spi",
                spiVersion = "2.0.0",
                role = "spiVersion 不兼容：期望 DISABLED（不是 BLOCKED），且无 requires 作为托词",
            ),
            FakePluginSpec(
                name = "fake-broken-descriptor",
                id = "", // 空 id —— 刻意非法
                spiVersion = "1.0.0",
                broken = BrokenKind.DESCRIPTOR,
                role = "描述符非法：实例化成功、读描述符时抛异常 → 期望 DISABLED",
            ),
            FakePluginSpec(
                name = "fake-broken-class",
                id = "fake-broken-class",
                spiVersion = "1.0.0",
                broken = BrokenKind.CLASS,
                role = "编译期就失败（引用不存在的类）→ jar 里没有实现类 → 期望 DISABLED",
            ),
            FakePluginSpec(
                name = "fake-broken-linkage",
                id = "fake-broken-linkage",
                spiVersion = "1.0.0",
                broken = BrokenKind.LINKAGE,
                role = "编译期有桩、运行期无桩 → NoClassDefFoundError（Error 家族）→ 期望 DISABLED",
            ),
            FakePluginSpec(
                name = "fake-broken-init",
                id = "fake-broken-init",
                spiVersion = "1.0.0",
                broken = BrokenKind.STATIC_INIT,
                role = "静态初始化失败 → ExceptionInInitializerError（Error 家族）→ 期望 DISABLED",
            ),
            FakePluginSpec(
                name = "fake-resource-leaker",
                id = "fake-resource-leaker",
                spiVersion = "1.0.0",
                role =
                    "泄漏防线载体：onStart 申请 2 个受管 executor + 周期任务，" +
                        "onStop 后心跳必须停（证明核心强制回收，而不是靠插件自觉）",
            ),
            FakePluginSpec(
                name = "fake-chain-a",
                id = CHAIN_A_ID,
                spiVersion = "1.0.0",
                requires = listOf(CapabilityRequirement(CHAIN_B_CAPABILITY, 1)),
                role = "依赖链头：只依赖 B。只放 A 时必须 BLOCKED；放了 B/C 后应自愈为 STARTED",
            ),
            FakePluginSpec(
                name = "fake-chain-b",
                id = CHAIN_B_ID,
                spiVersion = "1.0.0",
                provides = listOf(chainBCapability),
                requires = listOf(CapabilityRequirement(CHAIN_C_CAPABILITY, 1)),
                role = "链中段：既提供又依赖 —— 卸载不变量的关键角色",
            ),
            FakePluginSpec(
                name = "fake-chain-c",
                id = CHAIN_C_ID,
                spiVersion = "1.0.0",
                provides = listOf(chainCCapability),
                role = "链尾：不依赖任何东西，拓扑序里最先启动；b/a 在时卸载它必须 BLOCKED",
            ),
            FakePluginSpec(
                name = "fake-two-providers",
                id = "fake-two-providers",
                spiVersion = "1.0.0",
                provides = listOf(CrossService.capability),
                role = "与 fake-provider 提供同名同版本能力 → 注册表必须拒绝歧义，且核心不倒",
            ),
        )

    private val byName: Map<String, FakePluginSpec> = ALL.associateBy { it.name }

    fun of(name: String): FakePluginSpec =
        byName[name] ?: error("未知的假插件：$name。已知：${byName.keys.sorted().joinToString()}")

    /** 好插件（期望能正常装载的）。 */
    val healthy: List<FakePluginSpec> get() = ALL.filter { it.isHealthy }

    /** 刻意坏的插件。 */
    val broken: List<FakePluginSpec> get() = ALL.filter { !it.isHealthy }

    /** 依赖链三个插件，按【期望启动顺序】（拓扑序）给出。 */
    val chainInTopologicalOrder: List<FakePluginSpec> =
        listOf(of(CHAIN_C_ID), of(CHAIN_B_ID), of(CHAIN_A_ID))

    /**
     * 场景：只铺某一个子集。
     *
     * ⚠️ 提供这些具名场景而不是让测试自己挑 jar，是为了让"某个测试到底放了哪些插件"
     *    在失败消息里可读。测试自己拼 List<String> 时，红了以后第一件事往往是
     *    回去数到底放了几个——具名场景省掉这一步。
     */
    object Scenes {
        /** 最干净的一组：两个无依赖的插件。 */
        val minimal: List<FakePluginSpec> = listOf(of("fake-simple"), of("fake-provider"))

        /** provider + consumer：依赖满足，两者都应启动，且 provider 在前。 */
        val providerAndConsumer: List<FakePluginSpec> =
            listOf(of("fake-provider"), of("fake-consumer"))

        /** provider + consumer-v2：主版本不匹配 → consumer-v2 BLOCKED。 */
        val versionMismatch: List<FakePluginSpec> =
            listOf(of("fake-provider"), of("fake-consumer-v2"))

        /** 好插件 + 四种坏插件同处一目录：核心不得被拖垮。 */
        val healthyAmongBroken: List<FakePluginSpec> =
            listOf(of("fake-simple"), of("fake-provider")) + broken

        /** 完整依赖链。 */
        val fullChain: List<FakePluginSpec> = chainInTopologicalOrder

        /** 只有链头：A 必须 BLOCKED（B 不在）。 */
        val chainHeadOnly: List<FakePluginSpec> = listOf(of(CHAIN_A_ID))

        /** 歧义：两个插件提供同名同版本能力。 */
        val ambiguousProviders: List<FakePluginSpec> =
            listOf(of("fake-provider"), of("fake-two-providers"))
    }
}
