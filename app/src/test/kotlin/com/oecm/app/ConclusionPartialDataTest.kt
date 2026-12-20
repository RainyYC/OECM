package com.oecm.app

import com.oecm.host.store.DeviceRow
import com.oecm.host.store.SqliteStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * **缺数据不等于通过**（实测踩到的缺陷）：
 *
 * 只跑过 ① 组件时，"当前告警"这一项看不见任何告警 ⇒ 黑名单判据空转 ⇒ 结论 PASS（绿色通过），
 * 而它实际上**什么都没看见**。同样的还有：缺交叉链路时按"布纤登记"推期望，会得到一串**误报 FAIL**。
 *
 * 正确行为：判据需要的数据没采集 ⇒ 这一项**不跑**，记成 `DATA_NOT_COLLECTED`，
 * 界面上按"缺失/未跑"呈现，既不是通过也不是不合格。
 */
class ConclusionPartialDataTest {
    private fun xml(name: String): String =
        requireNotNull(javaClass.getResourceAsStream("/fixtures/$name")) {
            "缺少测试 fixture：/fixtures/$name"
        }.use { it.readBytes().toString(Charsets.UTF_8) }

    private fun runtime(dir: Path): AppRuntime {
        val cfg = dir.resolve("app.properties")
        java.nio.file.Files.writeString(
            cfg,
            listOf(
                "oecm.plugins.dir=${dir.resolve("plugins").asPropsValue()}",
                "oecm.web.enabled=false",
                "oecm.store.db=${dir.resolve("oecm.db").asPropsValue()}",
                "oecm.checks.config=" + CheckFixtures.writeChecksYaml(dir).asPropsValue(),
            ).joinToString("\n") + "\n",
        )
        // 判据要真插件才解析得动（没有插件 ⇒ 配置里声明的 kind 会被当成"不认识" ⇒ BadConfig）
        CheckFixtures.installAllPlugins(dir.resolve("plugins"))
        seedDeviceRow(dir.resolve("oecm.db"))
        return AppRuntime.assemble(
            AppConfigLoader.load(configPath = cfg, env = emptyMap()),
            AssemblyOverrides(startWatcher = false, discoverPlugins = true, env = emptyMap()),
        )
    }

    /**
     * 设备要先登记（`device_data` 有外键）。
     *
     * ⚠️ 必须在 **assemble 之前**写进同一个库文件：assemble 之后库已被 runtime 打开，
     *    再开第二个连接写同一个文件会与 WAL 打架（实测表现为外键失败）。
     */
    private fun seedDeviceRow(db: Path) {
        val store = SqliteStore.open(db)
        store.devices.insert(DeviceRow("DEV1", "127.0.0.1", 830, "SHA256:x", 1, 1L, "t"))
    }

    private fun seed(
        data: DeviceDataStore,
        vararg kinds: Pair<String, String>,
    ) {
        kinds.forEach { (kind, file) ->
            data.refresh(
                device = "DEV1",
                kind = kind,
                payload = xml(file).toByteArray(),
                entries = emptyList(),
                actor = "test",
                attemptId = "att-$kind",
            )
        }
    }

    @Test
    @DisplayName("★★ 只有组件数据 ⇒ 依赖告警/拓扑/交叉的检查项记 DATA_NOT_COLLECTED（不许绿）")
    fun missingDataIsNotPass(
        @TempDir dir: Path,
    ) {
        val rt = runtime(dir)
        try {
            seed(rt.deviceData, DeviceDataStore.Kind.COMPONENTS to "reply-get-components.xml")
            val out = InspectionConclusion.compute(rt.config, rt, "DEV1", emptyMap())
            assertTrue(out is InspectionConclusion.Outcome.Ok, "有一类数据就该出结论：$out")
            val ok = out as InspectionConclusion.Outcome.Ok

            // 缺的三类要如实报出来
            assertEquals(
                listOf(
                    DeviceDataStore.Kind.LINKS,
                    DeviceDataStore.Kind.TOPOLOGIES,
                    DeviceDataStore.Kind.ALARMS,
                ).sorted(),
                ok.missing.sorted(),
            )

            // 关键断言：当前告警（#7）**没有结果**，且被标成"还没采集"
            assertTrue(
                ok.report.reports.none { it.checkId == "7" },
                "缺告警数据时 #7 不该产出结果（空列表必然判通过）",
            )
            val notRun7 = ok.report.notRun.firstOrNull { it.checkId == "7" }
            assertTrue(notRun7 != null, "缺数据必须显式列进 notRun，不能静默省略")
            assertEquals(
                com.oecm.engine.InspectionReport.NotRunReason.DATA_NOT_COLLECTED,
                notRun7!!.reason,
                "原因必须是 DATA_NOT_COLLECTED（不是 PASS、也不是 FAILED）",
            )
        } finally {
            rt.close()
        }
    }

    @Test
    @DisplayName("★ 数据齐全 ⇒ 不再有多余的 DATA_NOT_COLLECTED（这条网不能把正常情况也判掉）")
    fun completeDataRunsEverything(
        @TempDir dir: Path,
    ) {
        val rt = runtime(dir)
        try {
            seed(
                rt.deviceData,
                DeviceDataStore.Kind.COMPONENTS to "reply-get-components.xml",
                DeviceDataStore.Kind.LINKS to "reply-get-cross-links.xml",
                DeviceDataStore.Kind.TOPOLOGIES to "reply-get-topologies.xml",
                DeviceDataStore.Kind.ALARMS to "reply-get-alarms.xml",
            )
            val out = InspectionConclusion.compute(rt.config, rt, "DEV1", emptyMap())
            assertTrue(out is InspectionConclusion.Outcome.Ok, "$out")
            val ok = out as InspectionConclusion.Outcome.Ok
            assertTrue(ok.missing.isEmpty(), "四类齐全不该再有 missing：${ok.missing}")
            assertFalse(
                ok.report.notRun.any { it.reason == com.oecm.engine.InspectionReport.NotRunReason.DATA_NOT_COLLECTED },
                "四类齐全时不该出现 DATA_NOT_COLLECTED：${ok.report.notRun.map { it.checkId to it.reason }}",
            )
            assertTrue(ok.report.reports.any { it.checkId == "7" }, "告警数据在，#7 必须跑")
        } finally {
            rt.close()
        }
    }
}
