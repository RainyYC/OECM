/*
 * OECM — session (test)
 * 会话配置：外部可配置 + [待验] 必须可机检（§9.3 禁止硬编码 / §11 读法约定）
 *
 * ============================================================================
 * 这批断言要挡住的是同一种失效：**假设值被当成契约**
 * ============================================================================
 * 交接记录（HANDOFF §4.1/§4.2）指出：空闲阈值、confirm-timeout、并发上限等
 * 全是"未经真机确认的假设"。注释写得再清楚，也拦不住下一个人把它当事实用。
 * 故这里把两件事变成断言：
 *   1. 每个 [待验] 项必须能经**外部配置**注入（否则运维只能改代码）
 *   2. 每个 [待验] 项必须带 §11 依据（否则它就是伪装成事实的假设）
 * 反过来，[VerificationBasis.MEASURED_ON_DEVICE] 也不是随便标的：
 * requestTimeout 必须挂 §4.8 实测（如果哪天有人把它改标成待验，这里也会红）。
 * ============================================================================
 */
package com.oecm.session

import com.oecm.plugin.PluginConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Duration

class SessionConfigTest {
    // ========================================================================
    // [待验] 必须可机检
    // ========================================================================

    @Test
    @DisplayName("§11 每个 [待验] 配置项都必须带依据，且依据必须指向 §11 的未验证项")
    fun pendingItemsMustCarrySection11Basis() {
        val entries = SessionConfig.DEFAULT.entries()
        assertEquals(
            SessionConfigKeys.ALL,
            entries.map { it.key }.toSet(),
            "每个受支持键都必须出现在 entries() 里 —— 漏一个，那个键就可能是隐藏的硬编码",
        )

        val pending = entries.filter { it.basis == VerificationBasis.PENDING_ON_DEVICE }
        assertTrue(pending.isNotEmpty(), "本模块确有未验证项；若这里为空，说明标注被误删了")
        pending.forEach { e ->
            assertTrue(e.note.isNotBlank(), "${e.key} 标为 [待验] 却没有依据")
            assertTrue(
                e.note.contains("§11"),
                "${e.key} 的 [待验] 依据必须指向 §11 未验证项（唯一权威清单），实际=${e.note}",
            )
        }

        // 反向：实测项也必须说清依据（否则"实测"两个字没有价值）
        entries.filter { it.basis == VerificationBasis.MEASURED_ON_DEVICE }.forEach { e ->
            assertTrue(e.note.contains("§4"), "${e.key} 标为 [实测] 必须指向 §4.x 的实测事实，实际=${e.note}")
        }
    }

    @Test
    @DisplayName("交接记录点名的假设值全部被标为 [待验]（不把它们伪装成确定值）")
    fun handoffNamedAssumptionsAreMarkedPending() {
        val byKey = SessionConfig.DEFAULT.entries().associateBy { it.key }
        // 交接记录 §4.1/§4.2 逐条点名的假设值：
        listOf(
            SessionConfigKeys.IDLE_TIMEOUT, // §4.1：空闲重连阈值
            SessionConfigKeys.CONFIRMED_TIMEOUT, // §4.2：confirm-timeout 取值
            SessionConfigKeys.MAX_CONCURRENT, // §11 C2：并发上限
            SessionConfigKeys.HEALTH_PROBE_INTERVAL, // §4.1 第二条缺口：主动巡检间隔
            SessionConfigKeys.CONFIRM_STRATEGY, // §4.2：空 <commit/> 确认形态
        ).forEach { key ->
            assertEquals(
                VerificationBasis.PENDING_ON_DEVICE,
                byKey.getValue(key).basis,
                "$key 是 §11 未验证项，不得标成实测值",
            )
        }

        // requestTimeout 是唯一有实测依据的（§4.8）。若被改标待验，说明依据被抹掉了。
        assertEquals(
            VerificationBasis.MEASURED_ON_DEVICE,
            byKey.getValue(SessionConfigKeys.REQUEST_TIMEOUT).basis,
            "requestTimeout 有 §4.8 实测依据（P95 2.26s），不应标成 [待验]",
        )
    }

    @Test
    @DisplayName("§9.3 每个 [待验] 项都能经外部配置注入（否则运维只能改代码）")
    fun everyPendingItemIsExternallyConfigurable() {
        // 一律给一个**明显不同于默认值**的合法取值：若某项没被真正接进加载器，
        // 它会静默留在默认值上，本断言即红。
        val injected =
            mapOf(
                SessionConfigKeys.IDLE_TIMEOUT to "7m",
                SessionConfigKeys.MAX_CONCURRENT to "3",
                SessionConfigKeys.CONNECT_TIMEOUT to "9s",
                SessionConfigKeys.CONFIRMED_TIMEOUT to "45s",
                SessionConfigKeys.REQUEST_TIMEOUT to "12s",
                SessionConfigKeys.HEALTH_PROBE_INTERVAL to "2m",
                SessionConfigKeys.CONFIRM_STRATEGY to "await-auto-rollback",
            )
        val cfg = SessionConfigLoader.from(injected)

        assertEquals(Duration.ofMinutes(7), cfg.idleTimeout)
        assertEquals(3, cfg.maxConcurrent)
        assertEquals(Duration.ofSeconds(9), cfg.connectTimeout)
        assertEquals(Duration.ofSeconds(45), cfg.confirmedTimeout)
        assertEquals(Duration.ofSeconds(12), cfg.requestTimeout)
        assertEquals(Duration.ofMinutes(2), cfg.effectiveHealthProbeInterval)
        assertEquals(ConfirmStrategy.AWAIT_AUTO_ROLLBACK, cfg.confirmStrategy)

        // 每个键都必须真的改变了某项配置（防"接了但没接上"）
        assertFalse(
            SessionConfigLoader.describe(cfg) == SessionConfigLoader.describe(SessionConfig.DEFAULT),
            "外部配置必须真的改变生效值",
        )
    }

    // ========================================================================
    // 加载器：解析与拒绝
    // ========================================================================

    @Test
    @DisplayName("时长支持 ISO-8601 与 10m/30s/500ms/2h/1d 简写")
    fun durationFormsAreSupported() {
        assertEquals(Duration.ofMinutes(10), SessionConfigLoader.duration("k", "PT10M"))
        assertEquals(Duration.ofMinutes(10), SessionConfigLoader.duration("k", "10m"))
        assertEquals(Duration.ofSeconds(30), SessionConfigLoader.duration("k", "30s"))
        assertEquals(Duration.ofMillis(500), SessionConfigLoader.duration("k", "500ms"))
        assertEquals(Duration.ofHours(2), SessionConfigLoader.duration("k", "2h"))
        assertEquals(Duration.ofDays(1), SessionConfigLoader.duration("k", "1d"))
    }

    @Test
    @DisplayName("§14.4 同一条原则：配置错误必须当场报错，不得静默回落默认值")
    fun badConfigFailsFastInsteadOfSilentlyDefaulting() {
        // 拼错的键：静默回落 = 运维"调了参数没反应"，且排查会指向设备而非配置
        val typo =
            assertThrows(SessionConfigException::class.java) {
                SessionConfigLoader.from(mapOf("session.idleTimeOut" to "10m"))
            }
        assertTrue(typo.message!!.contains("session.idleTimeOut"), "错误信息必须点出那个键")

        // 缺单位：`10` 是秒还是分钟无法确定，猜错就是个静默错误的超时窗口
        assertThrows(SessionConfigException::class.java) {
            SessionConfigLoader.from(mapOf(SessionConfigKeys.IDLE_TIMEOUT to "10"))
        }
        // 非法时长
        assertThrows(SessionConfigException::class.java) {
            SessionConfigLoader.from(mapOf(SessionConfigKeys.IDLE_TIMEOUT to "10x"))
        }
        // 非法整数
        assertThrows(SessionConfigException::class.java) {
            SessionConfigLoader.from(mapOf(SessionConfigKeys.MAX_CONCURRENT to "0"))
        }
        // 非法策略
        assertThrows(SessionConfigException::class.java) {
            SessionConfigLoader.from(mapOf(SessionConfigKeys.CONFIRM_STRATEGY to "maybe"))
        }
        // 单值合法但组合非法：巡检间隔 > 空闲阈值时巡检永远轮不到
        val combo =
            assertThrows(SessionConfigException::class.java) {
                SessionConfigLoader.from(
                    mapOf(
                        SessionConfigKeys.IDLE_TIMEOUT to "1m",
                        SessionConfigKeys.HEALTH_PROBE_INTERVAL to "10m",
                    ),
                )
            }
        assertTrue(combo.message!!.contains("healthProbeInterval"), "组合非法必须点出是哪个键引起的")
    }

    @Test
    @DisplayName("非 session. 前缀的键由调用方持有，本模块不得对它们提要求")
    fun foreignKeysAreIgnoredNotRejected() {
        val cfg =
            SessionConfigLoader.from(
                mapOf(
                    "check.engine.threads" to "4",
                    SessionConfigKeys.MAX_CONCURRENT to "2",
                ),
            )
        assertEquals(2, cfg.maxConcurrent)
    }

    @Test
    @DisplayName("§6.3 插件命名空间：可从 PluginConfig 加载（缺省项用默认值）")
    fun loadsFromPluginConfigNamespace() {
        val ns =
            mapOf(
                SessionConfigKeys.IDLE_TIMEOUT to "3m",
                "plugin.own.setting" to "x",
            )
        val pluginConfig =
            object : PluginConfig {
                override fun get(key: String): String? = ns[key]

                override fun getOrDefault(
                    key: String,
                    default: String,
                ): String = ns[key] ?: default

                override fun keys(): Set<String> = ns.keys
            }

        val cfg = SessionConfigLoader.from(pluginConfig)
        assertEquals(Duration.ofMinutes(3), cfg.idleTimeout)
        // 未提供的项保持默认（默认值自身也带 [待验] 标注）
        assertEquals(SessionConfig.DEFAULT.confirmedTimeout, cfg.confirmedTimeout)
    }

    // ========================================================================
    // 派生值与启动摘要
    // ========================================================================

    @Test
    @DisplayName("巡检间隔未显式配置时派生自 idleTimeout/2（避免两个常数漂移）")
    fun probeIntervalIsDerivedWhenNotSet() {
        val derived = SessionConfig(idleTimeout = Duration.ofMinutes(20))
        assertEquals(Duration.ofMinutes(10), derived.effectiveHealthProbeInterval)
        // 显式配置则覆盖派生
        val explicit =
            SessionConfig(
                idleTimeout = Duration.ofMinutes(20),
                healthProbeInterval = Duration.ofMinutes(1),
            )
        assertEquals(Duration.ofMinutes(1), explicit.effectiveHealthProbeInterval)

        // 关系约束：巡检必须早于空闲重连（否则巡检永远轮不到）
        assertThrows(IllegalArgumentException::class.java) {
            SessionConfig(
                idleTimeout = Duration.ofMinutes(1),
                healthProbeInterval = Duration.ofMinutes(2),
            )
        }
    }

    @Test
    @DisplayName("启动摘要把 [待验] 与 [实测] 一眼分开（真机排查时不必读注释）")
    fun startupSummaryMarksVerificationBasis() {
        val line = SessionConfigLoader.describe(SessionConfig.DEFAULT)
        assertTrue(line.contains("${SessionConfigKeys.IDLE_TIMEOUT}=PT10M[待验]"), "实际=$line")
        assertTrue(line.contains("${SessionConfigKeys.REQUEST_TIMEOUT}=PT30S[实测]"), "实际=$line")

        val pending = SessionConfigLoader.pendingVerification(SessionConfig.DEFAULT).map { it.key }
        assertTrue(SessionConfigKeys.IDLE_TIMEOUT in pending)
        assertFalse(SessionConfigKeys.REQUEST_TIMEOUT in pending)
    }
}
