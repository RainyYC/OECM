/*
 * OECM — plugin-loader
 * 核心 SPI 版本常量（§6.2「spiVersion 不兼容 → DISABLED」的判定基准）
 *
 * ⚠️ 【为什么这个常量必须由核心持有，而不是散落在各插件里】
 *
 *  §6.2 写「插件所依赖的 SPI 版本」，§6.3 写「spiVersion 不兼容 → 标记 DISABLED + 原因」。
 *  这两句话要能落地，前提是**核心自己有一个确定的 SPI 版本**。否则"兼容"无从判定：
 *  插件 A 说自己是 1.0.0、插件 B 说 2.0.0，核心必须能答出"我这一版 SPI 是几"。
 *
 *  选 1.0.0 而非跟随模块 version（0.1.0-P1）：后者是**产品版本**，会随每次发版变动，
 *  而 SPI 版本只在**接口形状变更**时才该动。把两者绑在一起会造成
 *  "改了产品号，全部插件一夜过期"——正是 §6.2 警示的那个代价。
 *
 * ⚠️ 【兼容性判定用主版本语义，与 CapabilityRequirement 一致】
 *  主版本相同即兼容（次版本变更应向后兼容）。这使核心可以从 1.0.0 升到 1.1.0
 *  而不需要重新编译任何插件。
 *
 * ⚠️ 【SPI 升级意味着所有已装插件过期】——这不是本实现的缺陷，是 §6.2 明确接受的代价：
 *  「所以插件只能依赖稳定 SPI，务实的做法是插件只依赖 plugin-api 这一小块」。
 *  故这里只放【一个】常量，不提供"放宽版本校验"的开关。放宽等于把这个代价
 *  从"编译期已知"推迟成"运行期才发现坏"，而热插拔场景下后者是最贵的失败方式。
 */
package com.oecm.plugin.loader

import com.oecm.plugin.Version

/**
 * 核心当前实现的 SPI 版本。
 *
 * 插件描述符里的 `spiVersion` 与之**主版本相同**即视为兼容。
 */
object SpiVersion {
    /** 核心 SPI 版本。当前为 1.0.0。 */
    const val CURRENT: String = "1.0.0"

    /** 核心 SPI 的主版本号。 */
    val CURRENT_MAJOR: Int = Version.parse(CURRENT).major

    /**
     * 判断插件声明的 spiVersion 是否与本核心兼容。
     *
     * @param declared 插件 [com.oecm.plugin.PluginDescriptor.spiVersion]，已由
     *                 `PluginDescriptor` 的 `init` 保证是 major.minor.patch 形式。
     * @return null 表示兼容；非 null 是给人读的不兼容原因（满足
     *         `PluginStatus` 对 DISABLED 必须带原因的要求）。
     *
     * ⚠️ 返回"原因字符串"而不是 Boolean，是刻意的：调用方若拿到 Boolean 还需自己
     *    拼错误消息，而拼出来的消息十有八九是"不兼容"三个字——运维拿它无从下手。
     *    这里直接把"插件针对 X 编译、核心是 Y、只有主版本相同才兼容"写全。
     */
    fun incompatibilityReason(declared: String): String? = incompatibilityReasonFor(declared, CURRENT)

    /**
     * 同 [incompatibilityReason]，但显式给出核心侧版本。
     *
     * ⚠️ 之所以需要这个重载：探查路径可能用"假想的核心版本"跑，
     *    以便在不改常量、不重新编译的前提下**测出"不兼容 → DISABLED"这条分支**。
     *    若只保留读常量的版本，这条分支就只能靠"改常量再重编译"来验证，
     *    而那种验证方式在实践中不会被执行——于是它长期处于"写了但从未跑过"的状态。
     *
     *    两个入口共用同一段判定逻辑（本方法），避免"测试路径与生产路径判定不一致"
     *    ——那会让测试的绿灯失去意义。
     */
    fun incompatibilityReasonFor(
        declared: String,
        coreVersion: String,
    ): String? {
        val declaredMajor = Version.parse(declared).major
        val coreMajor = Version.parse(coreVersion).major
        if (declaredMajor == coreMajor) return null
        return "spiVersion 不兼容：插件针对 SPI $declared（主版本 $declaredMajor）编译，" +
            "核心 SPI 为 $coreVersion（主版本 $coreMajor）；仅主版本相同才兼容。" +
            "SPI 主版本升级意味着全部已装插件过期，需按新 plugin-api 重新编译本插件。"
    }
}
