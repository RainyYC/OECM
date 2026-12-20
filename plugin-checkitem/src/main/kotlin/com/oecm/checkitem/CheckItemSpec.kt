/*
 * OECM — plugin-checkitem
 * 检查项插件的常量与描述符（§2 检查项 3 / §6.2 / §15）
 *
 * ============================================================================
 * 【为什么常量要集中在一个对象里，而不是散落在各处字符串】
 *
 * 本插件有三处必须逐字一致、且任何一处写错都不会报错的标识：
 *   1. `PluginDescriptor.id`（能力注册表主键 / 重复 id 判定的依据）
 *   2. `META-INF/oecm-plugin.properties` 里的 id / spiVersion / provides / requires
 *      （加载器在**不解类**的前提下读它做兼容性判定与依赖规划）
 *   3. `META-INF/services/com.oecm.plugin.Plugin` 里的实现类全限定名
 *
 * 三处不一致的失败形态都是"装了但没反应"或"启动即 DISABLED"，没有任何栈能指向
 * 那句写错的字符串。故这里只留**一个**来源，并用测试钉住三者两两一致
 * （见 `PluginWiringTest`）。
 *
 * ⚠️ spiVersion 语义（§6.2）：表示"本插件针对哪一版 plugin-api 编译"。
 *    兼容性按【主版本】判定，故这里写 1.0.0（plugin-loader 的 `SpiVersion.CURRENT`
 *    当前也是 1.0.0）。把它与产品版本（0.1.0-P1）绑在一起是错的：
 *    产品版本每次发版都动，会让"改了产品号 → 全部插件一夜过期"。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.plugin.Capability
import com.oecm.plugin.CapabilityRequirement
import com.oecm.plugin.PluginDescriptor
import java.time.Duration

/**
 * 本插件的全部对外标识（单一来源）。
 *
 * ⚠️ 本对象里的字符串会被 **构建产物** 引用（resources 下的两个 SPI 文件），
 *    故改动这里必须同步改资源文件；`PluginWiringTest` 会读回资源文件比对，
 *    不一致时测试红——这是唯一能挡住"改了 id 忘了改 properties"的手段。
 */
object CheckItemSpec {
    /** 插件 id（注册表主键）。与 jar 的 artifact 名 `oecm-plugin-checkitem` 呼应。 */
    const val PLUGIN_ID: String = "plugin-checkitem"

    /** 本插件针对哪一版 plugin-api 编译（§6.2）。兼容性按主版本判定。 */
    const val SPI_VERSION: String = "1.0.0"

    /** 检查项编号，与 §2 表格一致（"3" = TKP1OM256 输入光功率）。 */
    const val CHECK_ID: String = "3"

    /**
     * 本插件提供的能力名。
     *
     * ⚠️ 命名取 `check-item.<被检查的物理量>`，而不是 `check-3`：
     *    编号是**文档表里的序号**，一旦 §2 增删检查项就会错位，而"输入光功率"
     *    才是这件事的真实身份。参考 `CrossService.CAPABILITY_NAME` 的做法。
     */
    const val CAPABILITY_NAME: String = "check-item.input-power"

    /** 能力版本（major.minor.patch）。 */
    const val CAPABILITY_VERSION: String = "1.0.0"

    /**
     * 本插件【不依赖】任何能力。
     *
     * ⚠️ 这不是偷懒，而是本插件设计上成立的证据：
     *    检查项拿到的是核心注入的 [com.oecm.southbound.model.DeviceSnapshot]，
     *    它不自己拿会话、不发 RPC、不查能力注册表（§15 红线 1）。
     *    故 `requires` 为空是有意义的断言——`PluginWiringTest` 会钉住它，
     *    一旦有人为了"顺手读一下设备"而加一条 requires，测试就会红。
     */
    val REQUIREMENTS: List<CapabilityRequirement> = emptyList()

    /**
     * 建议调度间隔（§15：建议 ≥5min，受 §4.8 全量 get 4.6s 约束）。
     *
     * ⚠️ 这里取 §15 建议的**下限** 5min。取更长不会更安全（巡检是发现问题的唯一手段），
     *    取更短则会让"一次全量 get 4.6s / 652KB"的成本随检查项数量线性叠加。
     *    调度间隔本身不是判据阈值，故不在"阈值只能来自配置"（§15 红线 4）的范围内；
     *    真正的巡检周期由引擎调度器决定，本值只是插件自报的建议。
     */
    val INTERVAL: Duration = Duration.ofMinutes(5)

    /**
     * 本检查项的**配置校验口径**（§14.4）。
     *
     * ⚠️ 只允许"按布纤登记分集合"的基础判据（[RuleKind.POWER_BY_FIBER_PRESENCE]）：
     *    `equals_when_idle` 的"空闲"是从交叉成员推出来的，而真机证据（links=0 而
     *    topologies=126，两个事实互相独立）**证伪了该推导**；照旧口径判会得到 126 条误报。
     *    `not_equals` 仍允许，但**只用于 `role_overrides`**（SR/MON 这类常亮口）——
     *    例外集必须来自配置，不得硬编码（§15 红线 4/5）。
     * ⚠️ `allowCrossAware = false`：交叉感知是同一个被证伪推导的配套开关，
     *    与本项的判据会给出互相矛盾的期望。
     */
    val PROFILE: CheckConfigProfile =
        CheckConfigProfile(
            label = "检查项 3",
            allowedKinds = listOf(RuleKind.POWER_BY_FIBER_PRESENCE, RuleKind.NOT_EQUALS),
            requiredBaseKind = RuleKind.POWER_BY_FIBER_PRESENCE,
            allowCrossAware = false,
            whereGaps = mapOf("board_model" to ConfigCommon.BOARD_MODEL_GAP),
        )

    /** 插件提供的能力（与 properties 文件里的 `provides` 必须逐字一致）。 */
    val CAPABILITY: Capability = Capability(CAPABILITY_NAME, CAPABILITY_VERSION)

    /** 插件描述符（§6.2）。 */
    val DESCRIPTOR: PluginDescriptor =
        PluginDescriptor(
            id = PLUGIN_ID,
            spiVersion = SPI_VERSION,
            provides = listOf(CAPABILITY),
            requires = REQUIREMENTS,
        )

    // ---- 审计动作名（§9.1：插件只描述"我做了什么"，who 由核心补全）----

    /** 插件启动审计动作。 */
    const val AUDIT_ACTION_START: String = "check-item.start"

    /** 插件停止审计动作。 */
    const val AUDIT_ACTION_STOP: String = "check-item.stop"
}
