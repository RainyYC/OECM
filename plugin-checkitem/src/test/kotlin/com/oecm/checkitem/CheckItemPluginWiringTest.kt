/*
 * OECM — plugin-checkitem (test)
 * 各检查项插件（#1/#2/#4/#5/#6/#9/#10/#11）的接线与生命周期断言（§6.2 / §6.3 / §15）
 *
 * ============================================================================
 * 【为什么必须是独立于 PluginWiringTest 的一个文件】
 *
 * `PluginWiringTest` 钉的是检查项 3 这个**参考实现**（含它的嵌套 Lifecycle 枚举与
 * 主 jar 的 SPI 声明）。本次新增的三个检查项走 `BaseCheckItemPlugin` 基类、
 * 各自打成独立 jar，接线形态不同，故另立一组：
 *   - 每个插件 jar 的清单/SPI 资源 ↔ 代码描述符 必须逐字一致（加载器按清单规划）；
 *   - 主 jar 的 SPI 声明必须**只有一行**（一个 jar 一个插件，加载器明确拒绝多实现）；
 *   - 三个插件的 (pluginId / 能力名 / §2 编号) 两两不重复；
 *   - 生命周期五条（半启动 onStop / 未 STARTED 拒绝执行 / 卸载不留引用 /
 *     不申请受管资源 / 间隔来自插件私有配置）。
 *
 * ⚠️ 这些断言防的仍然是"装了但没反应"：类名写错、清单与代码不一致、
 *    两个插件抢同一个 id/能力——全都是**不会报错**的失败形态。
 * ============================================================================
 */
package com.oecm.checkitem

import com.oecm.plugin.Capability
import com.oecm.plugin.CapabilityRequirement
import com.oecm.plugin.CheckContext
import com.oecm.plugin.CoreContext
import com.oecm.plugin.ManagedSession
import com.oecm.plugin.Plugin
import com.oecm.plugin.Reply
import com.oecm.plugin.Rpc
import com.oecm.southbound.model.CheckStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Properties
import java.util.ServiceLoader

class CheckItemPluginWiringTest {
    /** 三个新插件 jar 的打包身份（slug → 资源目录；与 build.gradle.kts 里的清单一致）。 */
    private data class ExtraPlugin(
        val slug: String,
        val spec: CheckItemPluginSpec,
        val implClass: Class<out BaseCheckItemPlugin>,
        val checkId: String,
    )

    private val extras =
        listOf(
            // ---- 组件级（§2 检查项 1 / 2 / 10）----
            ExtraPlugin("board-config", BoardConfigSpec.PLUGIN, BoardConfigCheckItem::class.java, "1"),
            ExtraPlugin("board-status", BoardStatusSpec.PLUGIN, BoardStatusCheckItem::class.java, "2"),
            ExtraPlugin("port-fault-led", PortFaultLedSpec.PLUGIN, PortFaultLedCheckItem::class.java, "10"),
            // ---- 光口级（§2 检查项 4 / 5 / 6 / 11）----
            ExtraPlugin("output-power", OutputPowerSpec.PLUGIN, OutputPowerCheckItem::class.java, "4"),
            ExtraPlugin(
                "source-output-power",
                SourceOutputPowerSpec.PLUGIN,
                SourceOutputPowerCheckItem::class.java,
                "6",
            ),
            ExtraPlugin("laser-bias-current", LaserBiasSpec.PLUGIN, LaserBiasCheckItem::class.java, "5"),
            ExtraPlugin("port-usage", PortUsageSpec.PLUGIN, PortUsageCheckItem::class.java, "11"),
            // ---- 设备级（检查项 7 当前告警）----
            ExtraPlugin("alarm", AlarmSpec.PLUGIN, AlarmCheckItem::class.java, "7"),
            // ---- 哨兵两件套（检查项 8 下发结果 / 9 逐口状态）----
            // ⚠️ t21：#8 不再是"没有实现的写路径"——它读巡检前置那次下发的结果
            //    （`CheckContext.sentry`），本身不发命令。
            ExtraPlugin("sentry-start", SentryStartSpec.PLUGIN, SentryStartCheckItem::class.java, "8"),
            ExtraPlugin("sentry-state", SentryStateSpec.PLUGIN, SentryStateCheckItem::class.java, "9"),
        )

    // ========================================================================
    // 插件身份与资源（写错 = 装了但没反应）
    // ========================================================================

    @Nested
    @DisplayName("插件身份：id / 能力名 / §2 编号")
    inner class Identity {
        @Test
        @DisplayName("★ 三个插件的 pluginId、能力名、检查项编号两两不重复（且不与检查项 3 冲突）")
        fun `identities are distinct`() {
            val all =
                listOf(CheckItemSpec.DESCRIPTOR.id to CheckItemSpec.CAPABILITY_NAME) +
                    extras.map { it.spec.pluginId to it.spec.capabilityName }
            assertEquals(all.size, all.distinct().size, "插件 id 或能力名重复：$all")

            val ids = listOf(CheckItemSpec.CHECK_ID) + extras.map { it.checkId }
            assertEquals(ids.size, ids.distinct().size, "§2 检查项编号重复：$ids")
            assertEquals(
                setOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11"),
                ids.toSet(),
                "编号必须逐字等于 §2 表的序号（t22 补齐 #7 后，计划内 11 项全部有实现；#12 是产品裁决不做）",
            )
        }

        @Test
        @DisplayName("每个插件的描述符自洽：spiVersion 1.0.0、恰好一项能力、不依赖任何能力")
        fun `descriptors are well formed`() {
            extras.forEach { e ->
                val d = e.spec.descriptor
                assertEquals(e.spec.pluginId, d.id)
                assertEquals("1.0.0", d.spiVersion, "spiVersion 是 SPI 版本，不是产品版本（§6.2）")
                assertEquals(listOf(Capability(e.spec.capabilityName, "1.0.0")), d.provides)
                assertEquals(emptyList<CapabilityRequirement>(), d.requires, "检查项不依赖任何能力（§15 红线 1）")
                assertTrue(e.spec.interval.toMinutes() >= 5, "§15：建议间隔 ≥5min")
            }
        }

        @Test
        @DisplayName("插件实例的 id / descriptor 来自 spec（避免两处各写一份）")
        fun `instances expose the spec`() {
            extras.forEach { e ->
                val item = e.implClass.getDeclaredConstructor().newInstance()
                assertEquals(e.checkId, item.id)
                assertEquals(e.spec.descriptor, item.descriptor)
            }
        }
    }

    @Nested
    @DisplayName("打包资源：清单与 SPI 声明必须与代码描述符逐字一致")
    inner class Packaging {
        @Test
        @DisplayName("★ 每个插件 jar 的清单与代码描述符一致（加载器按清单规划、运行期按实例校验）")
        fun `manifest agrees with the code descriptor`() {
            extras.forEach { e ->
                val props = loadProperties(File("src/plugin-jars/${e.slug}/META-INF/oecm-plugin.properties"))
                val d = e.spec.descriptor

                assertEquals(d.id, props.getProperty("id"), "[${e.slug}] 清单 id 与代码不一致")
                assertEquals(d.spiVersion, props.getProperty("spiVersion"), "[${e.slug}] spiVersion 不一致")

                val provides =
                    props
                        .getProperty("provides")
                        .orEmpty()
                        .split(',')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .map { Capability.parseOrNull(it) ?: error("[${e.slug}] provides 项无法解析：'$it'") }
                assertEquals(d.provides, provides, "[${e.slug}] 清单 provides 与代码不一致")

                val requires =
                    props
                        .getProperty("requires")
                        .orEmpty()
                        .split(',')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .map { CapabilityRequirement.parseOrNull(it) ?: error("[${e.slug}] requires 项无法解析：'$it'") }
                assertEquals(emptyList<CapabilityRequirement>(), requires, "[${e.slug}] 本插件不得依赖任何能力")
            }
        }

        @Test
        @DisplayName("★ 每个插件 jar 的 SPI 声明恰好一行，且就是该实现类（写错则热插拔静默失效）")
        fun `service file declares exactly the implementation class`() {
            extras.forEach { e ->
                val text = File("src/plugin-jars/${e.slug}/META-INF/services/com.oecm.plugin.Plugin").readText()
                val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
                assertEquals(
                    listOf(e.implClass.name),
                    lines,
                    "[${e.slug}] SPI 声明必须是实现类的全限定名（每行一个）：$lines",
                )
            }
        }

        @Test
        @DisplayName("★ 主 jar 的 SPI 声明仍只有一行（一个 jar 一个插件：加载器明确拒绝多实现）")
        fun `main jar still declares a single plugin`() {
            val text = classpathText("META-INF/services/com.oecm.plugin.Plugin")
            val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            assertEquals(
                listOf(InputPowerCheckItem::class.java.name),
                lines,
                "把新检查项塞进主 jar 的 SPI 声明会让加载器面对多个 Plugin 实现（裁决不了 → DISABLED）；" +
                    "新检查项必须各自打 jar（见 build.gradle.kts）",
            )
        }

        @Test
        @DisplayName("主 jar 的清单未被改动（仍是检查项 3）")
        fun `main manifest untouched`() {
            val props = loadProperties(File("src/main/resources/META-INF/oecm-plugin.properties"))
            assertEquals("plugin-checkitem", props.getProperty("id"))
            assertEquals("check-item.input-power@1.0.0", props.getProperty("provides"))
        }

        @Test
        @DisplayName("ServiceLoader 能在运行时发现主插件（新插件的发现由各自的 jar 与集成验收覆盖）")
        fun `service loader discovers the main plugin`() {
            val discovered = ServiceLoader.load(Plugin::class.java).toList()
            assertTrue(
                discovered.any { it is InputPowerCheckItem },
                "ServiceLoader 未发现 ${InputPowerCheckItem::class.java.name}：${discovered.map { it::class.java.name }}",
            )
        }
    }

    // ========================================================================
    // 生命周期（§6.3）
    // ========================================================================

    @Nested
    @DisplayName("生命周期：各检查项与检查项 3 同规")
    inner class Lifecycle {
        @Test
        @DisplayName("★ onStop 在半启动状态可用，且幂等（否则失败的启动留下无法回收的残留）")
        fun `onStop works in half started states`() {
            extras.forEach { e ->
                val fresh = e.implClass.getDeclaredConstructor().newInstance()
                fresh.onStop()
                assertEquals(BaseCheckItemPlugin.Lifecycle.STOPPED, fresh.currentLifecycle)

                val loadedOnly = e.implClass.getDeclaredConstructor().newInstance()
                val ctx = FakeCoreContext(descriptor = e.spec.descriptor)
                loadedOnly.onLoad(ctx)
                loadedOnly.onStop()
                loadedOnly.onStop()
                assertEquals(BaseCheckItemPlugin.Lifecycle.STOPPED, loadedOnly.currentLifecycle)
                assertTrue(
                    ctx.auditEvents.any { it.action == BaseCheckItemPlugin.AUDIT_ACTION_STOP },
                    "[${e.slug}] 有上下文时必须留下停止审计：${ctx.auditEvents}",
                )
            }
        }

        @Test
        @DisplayName("★ 未 STARTED 不得执行检查（onStop 之后 / 从未装载都要显式失败）")
        fun `run requires started state`() {
            extras.forEach { e ->
                val snapshot = BoardFx.snapshot(BoardFx.healthyComponents())
                val ctx = FakeCheckContext(snapshot, healthyConfigFor(e.checkId))

                val neverLoaded = e.implClass.getDeclaredConstructor().newInstance()
                val e1 =
                    assertThrows(IllegalStateException::class.java) {
                        kotlinx.coroutines.runBlocking { neverLoaded.run(ctx) }
                    }
                assertTrue(e1.message!!.contains("STARTED"), e1.message!!)

                val stopped = e.implClass.getDeclaredConstructor().newInstance()
                stopped.onLoad(FakeCoreContext(descriptor = e.spec.descriptor))
                stopped.onStart()
                stopped.onStop()
                assertThrows(IllegalStateException::class.java) {
                    kotlinx.coroutines.runBlocking { stopped.run(ctx) }
                }
            }
        }

        @Test
        @DisplayName("★ onUnload 之后不得留下 CoreContext 引用（反射扫描字段，不是读代码相信）")
        fun `onUnload leaves no context reference`() {
            extras.forEach { e ->
                val item = e.implClass.getDeclaredConstructor().newInstance()
                item.onLoad(FakeCoreContext(descriptor = e.spec.descriptor))
                item.onStart()
                item.onStop()
                item.onUnload()
                assertEquals(BaseCheckItemPlugin.Lifecycle.UNLOADED, item.currentLifecycle)

                val leftover =
                    item::class.java.declaredFields.mapNotNull { f ->
                        f.isAccessible = true
                        val v = f.get(item)
                        if (v is CoreContext) "${f.name}=${v::class.java.name}" else null
                    }
                assertTrue(leftover.isEmpty(), "[${e.slug}] onUnload 后仍持有 CoreContext：$leftover")
            }
        }

        @Test
        @DisplayName("★ 全生命周期不申请任何受管资源、不查能力（FakeCoreContext 会当场抛错）")
        fun `no managed resources are requested`() {
            extras.forEach { e ->
                val ctx = FakeCoreContext(descriptor = e.spec.descriptor)
                val item = e.implClass.getDeclaredConstructor().newInstance()
                item.onLoad(ctx)
                item.onStart()
                // 用各检查项**自己**的配置跑一次（否则 #2 会因缺 value 而在配置校验阶段失败）
                kotlinx.coroutines.runBlocking {
                    item.run(
                        FakeCheckContext(BoardFx.snapshot(BoardFx.healthyComponents()), healthyConfigFor(e.checkId)),
                    )
                }
                item.onStop()
                item.onUnload()
                assertTrue(
                    ctx.forbiddenCalls.isEmpty(),
                    "[${e.slug}] 不得申请受管资源或查询能力（§6.3 / §15 红线 1）：${ctx.forbiddenCalls}",
                )
                assertEquals(
                    listOf(BaseCheckItemPlugin.AUDIT_ACTION_START, BaseCheckItemPlugin.AUDIT_ACTION_STOP),
                    ctx.auditEvents.map { it.action },
                    "[${e.slug}] 启动/停止各落一条审计",
                )
            }
        }

        @Test
        @DisplayName("间隔来自插件私有配置（onLoad 只做准备；非法值当场拒绝）")
        fun `interval comes from private config`() {
            extras.forEach { e ->
                val item = e.implClass.getDeclaredConstructor().newInstance()
                assertEquals(e.spec.interval, item.interval, "未配置时用 spec 的缺省间隔")

                val ctx =
                    FakeCoreContext(
                        descriptor = e.spec.descriptor,
                        pluginConfig = mapOf(BaseCheckItemPlugin.PRIVATE_KEY_INTERVAL_SECONDS to "600"),
                    )
                val configured = e.implClass.getDeclaredConstructor().newInstance()
                configured.onLoad(ctx)
                configured.onStart()
                assertEquals(600L, configured.interval.seconds)
                val start = ctx.auditEvents.single { it.action == BaseCheckItemPlugin.AUDIT_ACTION_START }
                assertEquals(e.checkId, start.detail["checkId"], "审计要能定位到是哪一项")
                assertEquals("600", start.detail["intervalSeconds"])

                val bad =
                    FakeCoreContext(
                        descriptor = e.spec.descriptor,
                        pluginConfig = mapOf(BaseCheckItemPlugin.PRIVATE_KEY_INTERVAL_SECONDS to "abc"),
                    )
                assertThrows(CheckConfigException::class.java) {
                    e.implClass
                        .getDeclaredConstructor()
                        .newInstance()
                        .onLoad(bad)
                }
            }
        }

        @Test
        @DisplayName("§15 红线 1 在结构上成立：新插件的成员里没有任何'能发 RPC'的类型")
        fun `no device access surface`() {
            val deviceAccessTypes =
                setOf(
                    Rpc::class.java.name,
                    Reply::class.java.name,
                    ManagedSession::class.java.name,
                    "com.oecm.plugin.DeviceDriver",
                )
            extras.forEach { e ->
                val classes =
                    listOf(
                        e.implClass,
                        BoardConfigJudge::class.java,
                        BoardStatusJudge::class.java,
                        PortFaultLedJudge::class.java,
                        PortPowerJudge::class.java,
                        LaserBiasJudge::class.java,
                        PortUsageJudge::class.java,
                        SentryStateJudge::class.java,
                    )
                classes.forEach { cls ->
                    val offenders = mutableListOf<String>()
                    for (f in cls.declaredFields) if (f.type.name in deviceAccessTypes) offenders += "字段 ${f.name}"
                    for (m in cls.declaredMethods) {
                        if (m.returnType.name in deviceAccessTypes) offenders += "方法 ${m.name} 返回 ${m.returnType.name}"
                        m.parameterTypes
                            .filter { it.name in deviceAccessTypes }
                            .forEach { offenders += "方法 ${m.name} 参数 ${it.name}" }
                    }
                    assertTrue(offenders.isEmpty(), "${cls.name} 出现设备访问面（§15 红线 1）：$offenders")
                }
            }
        }

        @Test
        @DisplayName("CheckContext 也没有发送能力（本插件不绕过 SPI 的类型约束）")
        fun `check context has no send capability`() {
            val ctxMethods = CheckContext::class.java.declaredMethods.map { it.name.lowercase() }
            assertTrue(
                ctxMethods.none { it.contains("rpc") || it.contains("send") || it.contains("session") },
                "CheckContext 疑似提供了取数能力：$ctxMethods",
            )
        }
    }

    @Nested
    @DisplayName("结果契约")
    inner class ResultContract {
        @Test
        @DisplayName("Report.checkId 等于 §2 编号；结果状态只用 §13.4 的枚举")
        fun `reports carry the right check id`() {
            extras.forEach { e ->
                val item = e.implClass.getDeclaredConstructor().newInstance()
                item.onLoad(FakeCoreContext(descriptor = e.spec.descriptor))
                item.onStart()
                val cfg = healthyConfigFor(e.checkId)
                val report =
                    kotlinx.coroutines.runBlocking {
                        item.run(FakeCheckContext(BoardFx.snapshot(BoardFx.healthyComponents()), cfg))
                    }
                assertEquals(e.checkId, report.checkId)
                assertTrue(
                    CheckStatus.entries.containsAll(report.results.map { it.status }.toSet()),
                    "[${e.slug}] 出现了 §13.4 之外的状态",
                )
                assertTrue(
                    report.results.none { it.status == CheckStatus.DISABLED },
                    "DISABLED 是配置层对 enabled=false 的表达，不由插件自行产出",
                )
            }
        }

        @Test
        @DisplayName("检查项 1/2 的 subject 是板卡组件名，检查项 10 的是端口名（§14.2 的 subject 粒度）")
        fun `subjects follow section 14_2`() {
            val boards = runBoardConfig(BoardFx.snapshot(BoardFx.healthyComponents()), CfgBoards.check1())
            assertTrue(
                boards.all {
                    it.subject.startsWith("OCS-") ||
                        it.subject.startsWith("MCU-") ||
                        it.subject.startsWith("FAN-") ||
                        it.subject.startsWith("PSU-")
                },
            )

            val ports =
                runFaultLed(
                    PortLedFx.snapshot(listOf(PortLedFx.dark("PORT-1-1-1"))),
                    CfgLed.check10(roleRules = CfgLed.BUSINESS_ROLE_ONLY),
                )
            assertEquals(listOf("PORT-1-1-1"), ports.map { it.subject })
        }

        @Test
        @DisplayName("检查项 3 的生命周期常量与新插件的审计动作一致（四个插件不得分叉）")
        fun `audit action names agree across plugins`() {
            assertEquals(CheckItemSpec.AUDIT_ACTION_START, BaseCheckItemPlugin.AUDIT_ACTION_START)
            assertEquals(CheckItemSpec.AUDIT_ACTION_STOP, BaseCheckItemPlugin.AUDIT_ACTION_STOP)
        }
    }

    // ========================================================================
    // 工具
    // ========================================================================

    /** 各检查项在"设备一切正常"形态下的一份可用配置（用于生命周期类断言）。 */
    private fun healthyConfigFor(checkId: String): Map<String, Any?> =
        when (checkId) {
            "1" -> CfgBoards.check1()
            "2" -> CfgStatus.check2()
            "10" -> CfgLed.check10(roleRules = CfgLed.BUSINESS_ROLE_ONLY)
            "4" -> CfgOutPower.check4()
            "5" -> CfgLaser.check5()
            "6" -> CfgOutPower.check6()
            "11" -> CfgUsage.check11()
            "9" -> CfgSentry.check9()
            // ⚠️ #8 没有配置键（判据表由产品给定）；它的判据输入是本轮哨兵结局，
            //    接线测试只验"能跑出结果"，故空配置即可。
            "8" -> emptyMap()
            // ⚠️ #7 的判据只有 rule（黑名单缺省用规格 31 项），故只给最小配置。
            "7" -> mapOf("rule" to mapOf("kind" to "blacklist_absent"))
            else -> error("接线测试未覆盖检查项 $checkId：新增检查项时请同时补 Cfg 构造")
        }

    private fun classpathText(resource: String): String {
        val stream =
            javaClass.classLoader.getResourceAsStream(resource)
                ?: error("类路径上找不到资源 $resource")
        return stream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
    }

    private fun loadProperties(file: File): Properties {
        assertTrue(file.isFile, "找不到 ${file.absolutePath}：本断言依赖 Gradle 以【模块目录】为测试工作目录")
        return file.reader(StandardCharsets.UTF_8).use { Properties().apply { load(it) } }
    }
}
