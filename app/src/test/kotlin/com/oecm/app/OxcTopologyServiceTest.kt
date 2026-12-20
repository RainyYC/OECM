/*
 * OECM — app (test)
 * 组网拓扑后端主路径：持久化/幂等/丢弃导入交叉/绑定状态/刷新与晚到结果丢弃
 */
package com.oecm.app

import com.oecm.host.device.FileDeviceTable
import com.oecm.host.security.CredentialStore
import com.oecm.host.security.DeviceCredential
import com.oecm.host.security.Secret
import com.oecm.host.store.SqliteStore
import com.oecm.plugin.Reply
import com.oecm.plugin.Rpc
import com.oecm.southbound.transport.NetconfTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger

@Timeout(60)
class OxcTopologyServiceTest {
    @AfterEach
    fun cleanup() {
        runCatching { CredentialStore.clear() }
    }

    private class MutableClock(
        var now: Instant,
    ) : Clock() {
        override fun instant(): Instant = now

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this
    }

    private class FakeTransport(
        private val handler: suspend () -> Reply,
    ) : NetconfTransport {
        val rpcs = AtomicInteger()
        val closed = AtomicInteger()
        override val protocol: String get() = "fake"

        override suspend fun rpc(request: Rpc): Reply {
            rpcs.incrementAndGet()
            return handler()
        }

        override fun close() {
            closed.incrementAndGet()
        }
    }

    private inner class Fixture(
        dir: Path,
    ) : AutoCloseable {
        val store: SqliteStore = SqliteStore.open(dir.resolve("oecm.db"))
        val devices: FileDeviceTable = FileDeviceTable.open(dir.resolve("devices"))
        val catalog = DeviceCatalog(devices)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val clock = MutableClock(Instant.parse("2026-12-17T11:00:00Z"))
        val transports = ArrayList<FakeTransport>()
        var handler: suspend (String) -> Reply = { error("未配置设备响应") }
        val service: OxcTopologyService = newService()

        fun newService(parent: CoroutineScope = scope): OxcTopologyService =
            OxcTopologyService(
                store = store,
                catalog = { catalog },
                env = emptyMap(),
                clock = clock,
                transportFactory = { profile, _, _ ->
                    FakeTransport { handler(profile.id) }.also { transports += it }
                },
                parentScope = parent,
                refreshIntervalMs = 10_000,
                freshnessMs = 20_000,
                staleRetentionMs = 60_000,
                readTimeoutMs = 2_000,
                maxConcurrentReads = 4,
                autoSchedule = false,
            )

        fun addDevice(
            id: String,
            host: String,
            fingerprint: String? = "SHA256:ok",
            credential: Boolean = true,
        ) {
            devices.create(id, host, 830, fingerprint, "test")
            if (credential) {
                CredentialStore.store(
                    DeviceCredential(host = id, username = "u", password = Secret.of("p".toCharArray())),
                )
            }
        }

        override fun close() {
            runCatching { service.close() }
            scope.cancel()
        }
    }

    private fun mixedBody(
        requestId: String = "Send_Alg_Topo",
        group2: String = "2",
        fullCrosses: String =
            """[{"node_id":"192.0.2.10","a_port_id":"1","b_port_id":"99","marker":"FULL_CROSS_MARKER_XYZ"}]""",
        superPod: String = "NULL",
    ): String =
        """
        {"version":"v4.0.261230","request_id":"$requestId","message_type":"IMPORT_FULL_TOPO",
         "topology":{"super_pod_id":"$superPod",
           "oxc_nodes":[{"node_id":"192.0.2.10","port_num":272}],
           "leaf_nodes":[{"node_id":"192.0.2.21","group_id":"1"},{"node_id":"192.0.2.22","group_id":"$group2"}],
           "edges":[
             {"a_node_id":"192.0.2.10","a_node_port_id":"1","b_node_id":"192.0.2.21","b_node_port_id":"400GE1/0/17"},
             {"a_node_id":"192.0.2.22","a_node_port_id":"400GE1/0/18","b_node_id":"192.0.2.10","b_node_port_id":"5"}
           ],
           "full_oxc_crosses":$fullCrosses}}
        """.trimIndent()

    private fun linksXml(vararg pairs: Triple<Int, Int, String?>): String =
        buildString {
            append(
                """<data xmlns="urn:ietf:params:xml:ns:netconf:base:1.0"><links xmlns="urn:huawei:params:xml:ns:yang:oxc-cross">""",
            )
            for ((src, dst, extra) in pairs) {
                append("<link><src-port>PORT-1-1-$src</src-port><dst-port>PORT-1-1-$dst</dst-port>")
                if (extra != null) append(extra)
                append("</link>")
            }
            append("</links></data>")
        }

    private fun await(
        timeoutMs: Long = 5_000,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (!condition()) {
            if (System.nanoTime() > deadline) error("等待条件超时（${timeoutMs}ms）")
            Thread.sleep(10)
        }
    }

    @Test
    @DisplayName("T03/T04/T06：导入→等待→FRESH；full_oxc_crosses 绝不落库/进视图；幂等与同请求改映射")
    fun importPersistenceIdempotenceAndDiscardCrosses(
        @TempDir dir: Path,
    ) {
        val f = Fixture(dir)
        try {
            f.addDevice("dev-oxc", "192.0.2.10")
            // 首次读取卡在闸门上，以观察 PENDING/LOADING。
            val gate = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            var gated = true
            f.handler = { id ->
                if (id == "dev-oxc" && gated) {
                    started.complete(Unit)
                    gate.await()
                }
                Reply(
                    linksXml(
                        Triple(
                            1,
                            5,
                            "<cross-mode>TWO_WAY</cross-mode><src-dst-state>LINK_UP</src-dst-state><dst-src-state>LINK_UP</dst-src-state>",
                        ),
                    ),
                )
            }

            // 未导入：极简响应，刷新 409 语义对应 NotImported。
            assertEquals("""{"state":"NOT_IMPORTED","revision":0}""", f.service.viewJson())
            assertEquals(RefreshOutcome.NotImported, f.service.requestRefresh())

            val first = f.service.importJson(mixedBody())
            assertTrue(first is TopologyImportOutcome.Success, "$first")
            first as TopologyImportOutcome.Success
            assertEquals(1, first.revision)
            assertTrue(first.changed)
            assertEquals(2, first.summary.mappedPortCount)
            assertEquals(1, first.summary.oxcCount)
            assertEquals(2, first.summary.groupCount)
            assertEquals(0, first.summary.ignoredEdgeCount)
            assertEquals(0, first.summary.duplicateEdgeCount)
            assertTrue(first.warnings.isEmpty())

            runBlocking { started.await() }
            val pending = f.service.viewJson()
            assertTrue(pending.contains("\"state\":\"LOADING\""), pending)
            assertTrue(pending.contains("\"status\":\"PENDING\""), pending)
            assertTrue(pending.contains("\"no\":1"), pending)
            assertTrue(pending.contains("\"no\":5"), pending)
            assertFalse(pending.contains("\"arcs\":[{\"src\""), "首读未完成不绘制交叉：$pending")

            gate.complete(Unit)
            await { f.service.viewJson().contains("\"status\":\"FRESH\"") }
            val fresh = f.service.viewJson()
            assertTrue(fresh.contains("\"state\":\"READY\""), fresh)
            assertTrue(fresh.contains("\"groupA\":\"1\",\"groupB\":\"2\",\"count\":1,\"staleCount\":0"), fresh)
            assertFalse(fresh.contains("FULL_CROSS_MARKER_XYZ"))
            assertFalse(fresh.contains("99"), "导入的虚假 1-99 交叉不得出现：$fresh")
            gated = false
            val rpcsAfterFirst = f.transports.sumOf { it.rpcs.get() }
            assertEquals(1, rpcsAfterFirst)

            // 语义相同：只改请求 ID / super_pod_id / 导入交叉 / 字段顺序 ⇒ changed=false，不增版、不触发读取。
            val same =
                f.service.importJson(
                    mixedBody(
                        requestId = "another-req",
                        fullCrosses = """{"junk":["totally","different"],"x":1}""",
                        superPod = "POD-OTHER",
                    ),
                ) as TopologyImportOutcome.Success
            assertFalse(same.changed)
            assertEquals(1, same.revision)
            assertEquals(1, f.transports.sumOf { it.rpcs.get() }, "语义未变不得触发设备读取")
            await { f.service.viewJson().contains("\"status\":\"FRESH\"") }

            // 持久化检查：只存规范化投影，不存在导入交叉原文/字段。
            val meta = f.store.networkTopology.meta()!!
            assertEquals(1, meta.revision)
            assertEquals(
                1,
                f.store.networkTopology
                    .oxcs()
                    .size,
            )
            assertEquals(
                2,
                f.store.networkTopology
                    .attachments()
                    .size,
            )
            f.service.close()
            for (name in listOf("oecm.db", "oecm.db-wal", "oecm.db-shm")) {
                val p = dir.resolve(name)
                if (Files.exists(p)) {
                    val bytes = Files.readAllBytes(p)
                    val text = String(bytes, Charsets.ISO_8859_1)
                    assertFalse(text.contains("FULL_CROSS_MARKER_XYZ"), "$name 不应包含导入的 full_oxc_crosses 内容")
                    assertFalse(text.contains("full_oxc_crosses"), "$name 不应存在导入交叉字段")
                }
            }
        } finally {
            f.close()
        }
    }

    @Test
    @DisplayName("T04：相同 request_id 改有效映射 ⇒ 新 revision 全量替换，旧映射不残留")
    fun sameRequestIdChangedMappingReplacesWholeTopology(
        @TempDir dir: Path,
    ) {
        val f = Fixture(dir)
        try {
            f.addDevice("dev-oxc", "192.0.2.10")
            f.handler = { Reply(linksXml()) }
            val one =
                f.service.importJson(
                    mixedBody(group2 = "2", requestId = "same-req"),
                ) as TopologyImportOutcome.Success
            assertEquals(1, one.revision)
            val two =
                f.service.importJson(
                    mixedBody(group2 = "3", requestId = "same-req"),
                ) as TopologyImportOutcome.Success
            assertTrue(two.changed)
            assertEquals(2, two.revision)
            val atts = f.store.networkTopology.attachments()
            assertEquals(2, atts.size)
            assertFalse(atts.any { it.groupId == "2" }, "旧映射必须被整体替换：$atts")
            assertTrue(atts.any { it.groupId == "3" })
            // 版本切换后新只读索引为 PENDING（不能沿用旧版本计数/交叉）。
            val view = f.service.viewJson()
            assertTrue(view.contains("\"revision\":2"), view)
            assertFalse(view.contains("\"groupA\":\"1\",\"groupB\":\"2\""), "旧版本组对不得残留：$view")
        } finally {
            f.close()
        }
    }

    @Test
    @DisplayName("重启：从数据库重建拓扑索引，设备快照不恢复；首读完成后才有交叉")
    fun restartRebuildsTopologyWithoutDeviceSnapshot(
        @TempDir dir: Path,
    ) {
        val f = Fixture(dir)
        try {
            f.addDevice("dev-oxc", "192.0.2.10")
            f.handler = { Reply(linksXml(Triple(1, 5, null))) }
            f.service.importJson(mixedBody())
            await { f.service.viewJson().contains("\"status\":\"FRESH\"") }
            f.service.close()
        } finally {
            f.scope.cancel()
        }
        val f2 = Fixture(dir)
        val parent = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            f2.addDevice("dev-oxc", "192.0.2.10")
            val restarted = f2.newService(parent)
            // 构造后尚未 start/读取：拓扑在、设备读数为 PENDING、无弧线。
            val before = restarted.viewJson()
            assertTrue(before.contains("\"revision\":1"), before)
            assertTrue(before.contains("\"status\":\"PENDING\""), before)
            assertTrue(before.contains("\"ports\":[{\"no\":1"), before)
            assertFalse(before.contains("\"arcs\":[{\"src\""), "重启不得凭空恢复交叉：$before")
            f2.handler = { Reply(linksXml(Triple(1, 5, null))) }
            restarted.start()
            await { restarted.viewJson().contains("\"status\":\"FRESH\"") }
            assertTrue(restarted.viewJson().contains("\"count\":1"))
            restarted.close()
        } finally {
            parent.cancel()
            f2.close()
        }
    }

    @Test
    @DisplayName("T09：失败保留旧值 60 秒；过期转 UNAVAILABLE；成功空表清空旧弧线")
    fun failureRetainsStaleThenEmptySuccessClears(
        @TempDir dir: Path,
    ) {
        val f = Fixture(dir)
        try {
            f.addDevice("dev-oxc", "192.0.2.10")
            f.handler = { Reply(linksXml(Triple(1, 5, "<cross-mode>TWO_WAY</cross-mode>"))) }
            f.service.importJson(mixedBody())
            await { f.service.viewJson().contains("\"status\":\"FRESH\"") }
            val takenAt1 = f.clock.now

            // 10 秒后读取失败：保留上次成功（STALE），错误码与 takenAt 可区分。
            f.clock.now = f.clock.now.plusSeconds(10)
            f.handler = { error("模拟设备取数失败") }
            val r1 = f.service.requestRefresh()
            assertTrue(r1 is RefreshOutcome.Accepted)
            await { f.service.viewJson().contains("\"status\":\"STALE\"") }
            val stale = f.service.viewJson()
            assertTrue(stale.contains("\"errorCode\":\"cross_links_unavailable\""), stale)
            assertTrue(stale.contains("\"takenAt\":\"$takenAt1\""), "失败不得刷新成功时间：$stale")
            assertTrue(stale.contains("\"groupA\":\"1\",\"groupB\":\"2\",\"count\":1,\"staleCount\":1"), stale)
            assertTrue(stale.contains("\"state\":\"PARTIAL\""), stale)

            // 超过 60 秒：不贡献任何计数、不显示旧弧线，但保留最后成功时间与原因。
            f.clock.now = takenAt1.plusSeconds(61)
            val expired = f.service.viewJson()
            assertTrue(expired.contains("\"status\":\"UNAVAILABLE\""), expired)
            assertTrue(expired.contains("\"state\":\"UNAVAILABLE\""), expired)
            assertTrue(expired.contains("\"arcs\":[]"), expired)
            assertTrue(expired.contains("\"edges\":[]"), "全部不可用时不显示 0 条边：$expired")
            assertTrue(expired.contains("\"takenAt\":\"$takenAt1\""), expired)

            // 恢复并成功返回空表：清空旧弧线，明确是 0 而不是未知。
            val takenAt2 = f.clock.now
            f.handler = { Reply(linksXml()) }
            val r2 = f.service.requestRefresh()
            assertTrue(r2 is RefreshOutcome.Accepted)
            await { f.service.viewJson().contains("\"status\":\"FRESH\"") }
            val cleared = f.service.viewJson()
            assertTrue(cleared.contains("\"state\":\"READY\""), cleared)
            assertTrue(cleared.contains("\"takenAt\":\"$takenAt2\""), cleared)
            assertTrue(cleared.contains("\"arcs\":[]"), cleared)
            assertTrue(cleared.contains("\"edges\":[]"), cleared)
            await { f.service.viewJson().contains("\"manualRefresh\":{\"id\":\"r-2\",\"status\":\"DONE\"") }
        } finally {
            f.close()
        }
    }

    @Test
    @DisplayName("手动刷新：在途任务复用（coalesced）且不重复发 RPC；完成后 DONE")
    fun manualRefreshCoalescesInFlight(
        @TempDir dir: Path,
    ) {
        val f = Fixture(dir)
        try {
            f.addDevice("dev-oxc", "192.0.2.10")
            f.handler = { Reply(linksXml(Triple(1, 5, null))) }
            f.service.importJson(mixedBody())
            await { f.service.viewJson().contains("\"status\":\"FRESH\"") }
            val rpcsBefore = f.transports.sumOf { it.rpcs.get() }

            val gate = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            f.handler = {
                started.complete(Unit)
                gate.await()
                Reply(linksXml(Triple(1, 5, null)))
            }
            val first = (f.service.requestRefresh() as RefreshOutcome.Accepted).value
            assertEquals(202, first.status)
            assertEquals(1, first.revision)
            assertFalse(first.coalesced)
            runBlocking { started.await() }
            val inFlight = f.service.viewJson()
            assertTrue(inFlight.contains("\"refreshing\":true"), inFlight)
            assertTrue(inFlight.contains("\"status\":\"RUNNING\""), inFlight)
            val second = (f.service.requestRefresh() as RefreshOutcome.Accepted).value
            assertEquals(first.refreshId, second.refreshId, "同版本在途手动轮次必须合并")
            assertTrue(second.coalesced)
            gate.complete(Unit)
            await { f.service.viewJson().contains("\"status\":\"DONE\"") }
            val done = f.service.viewJson()
            assertTrue(
                done.contains("\"manualRefresh\":{\"id\":\"${first.refreshId}\",\"status\":\"DONE\",\"finishedAt\":\""),
                done,
            )
            assertEquals(rpcsBefore + 1, f.transports.sumOf { it.rpcs.get() }, "两次手动请求只发一次 RPC")
        } finally {
            f.close()
        }
    }

    @Test
    @DisplayName("T11：旧 revision 晚到结果丢弃；移除设备不再轮询；换映射时旧请求释放后才发起新读")
    fun lateOldRevisionIsDiscardedAndNewReadWaitsForRelease(
        @TempDir dir: Path,
    ) {
        val f = Fixture(dir)
        try {
            f.addDevice("dev-oxc", "192.0.2.10")
            val oldGate = CompletableDeferred<Unit>()
            val oldStarted = CompletableDeferred<Unit>()
            val newGate = CompletableDeferred<Unit>()
            val newStarted = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            f.handler = { id ->
                if (id == "dev-oxc") {
                    if (calls.incrementAndGet() == 1) {
                        oldStarted.complete(Unit)
                        oldGate.await()
                        Reply(linksXml(Triple(1, 5, null)))
                    } else {
                        newStarted.complete(Unit)
                        newGate.await()
                        Reply(linksXml(Triple(1, 5, null)))
                    }
                } else {
                    Reply(linksXml())
                }
            }
            f.service.importJson(mixedBody(requestId = "rev1"))
            runBlocking { oldStarted.await() }
            // 旧版本读取仍占用该设备时，导入新版本（同 IP 改映射为 G1–G3）。
            val second =
                f.service.importJson(
                    mixedBody(requestId = "rev2", group2 = "3"),
                ) as TopologyImportOutcome.Success
            assertEquals(2, second.revision)
            Thread.sleep(80)
            assertEquals(1, calls.get(), "旧请求释放前不得对同一设备发起并发新读")
            oldGate.complete(Unit)
            // 旧结果晚到：丢弃；随后为 revision 2 发起新读。
            runBlocking { newStarted.await() }
            assertEquals(2, calls.get())
            newGate.complete(Unit)
            await { f.service.viewJson().contains("\"status\":\"FRESH\"") }
            await { f.transports.sumOf { it.closed.get() } == 2 }
            val view = f.service.viewJson()
            assertTrue(view.contains("\"revision\":2"), view)
            assertTrue(view.contains("\"groupA\":\"1\",\"groupB\":\"3\",\"count\":1"), "只按新映射聚合：$view")
            assertFalse(view.contains("\"groupA\":\"1\",\"groupB\":\"2\""), view)
        } finally {
            f.close()
        }
    }

    @Test
    @DisplayName("T12：未纳管/未确认信任/无凭据/绑定不唯一只作为运行条件，不销毁拓扑且不碰设备")
    fun bindingConditionsAreWarningsNotTopologyDestruction(
        @TempDir dir: Path,
    ) {
        val f = Fixture(dir)
        try {
            // .10 未纳管；.11 信任未确认；.12 无凭据；.13 两台设备同管理 IP（绑定不唯一）。
            f.addDevice("b-untrusted", "192.0.2.11", fingerprint = null, credential = true)
            f.addDevice("c-nocred", "192.0.2.12", fingerprint = "SHA256:ok", credential = false)
            f.addDevice("d1-dup", "192.0.2.13", fingerprint = "SHA256:ok", credential = true)
            f.addDevice("d2-dup", "192.0.2.13", fingerprint = "SHA256:ok", credential = true)
            val body =
                """
                {"version":"v4.0.261230","request_id":"bind","message_type":"IMPORT_FULL_TOPO",
                 "topology":{
                   "oxc_nodes":[{"node_id":"192.0.2.10","port_num":272},{"node_id":"192.0.2.11","port_num":272},
                                {"node_id":"192.0.2.12","port_num":272},{"node_id":"192.0.2.13","port_num":272}],
                   "leaf_nodes":[{"node_id":"192.0.2.21","group_id":"1"},{"node_id":"192.0.2.22","group_id":"2"},
                                 {"node_id":"192.0.2.23","group_id":"3"},{"node_id":"192.0.2.24","group_id":"4"}],
                   "edges":[
                     {"a_node_id":"192.0.2.10","a_node_port_id":"1","b_node_id":"192.0.2.21","b_node_port_id":"p1"},
                     {"a_node_id":"192.0.2.11","a_node_port_id":"1","b_node_id":"192.0.2.22","b_node_port_id":"p1"},
                     {"a_node_id":"192.0.2.12","a_node_port_id":"1","b_node_id":"192.0.2.23","b_node_port_id":"p1"},
                     {"a_node_id":"192.0.2.13","a_node_port_id":"1","b_node_id":"192.0.2.24","b_node_port_id":"p1"}
                   ]}}
                """.trimIndent()
            val r = f.service.importJson(body) as TopologyImportOutcome.Success
            val warnings = r.warnings.associate { it.oxcIp to it.code }
            assertEquals("not_managed", warnings["192.0.2.10"])
            assertEquals("trust_not_confirmed", warnings["192.0.2.11"])
            assertEquals("credential_unavailable", warnings["192.0.2.12"])
            assertEquals("binding_not_unique", warnings["192.0.2.13"])
            assertTrue(f.transports.isEmpty(), "绑定不满足时一次设备也不能碰")
            // 绑定失败也以一次“尝试”落定（PENDING → UNAVAILABLE），等待四台都完成。
            await {
                val v = f.service.viewJson()
                Regex("\"status\":\"UNAVAILABLE\"").findAll(v).count() == 4 && !v.contains("\"refreshing\":true")
            }
            val view = f.service.viewJson()
            assertTrue(view.contains("\"revision\":1"), view)
            assertEquals(4, Regex("\"status\":\"UNAVAILABLE\"").findAll(view).count(), view)
            assertTrue(view.contains("\"errorCode\":\"not_managed\""), view)
            assertTrue(view.contains("\"errorCode\":\"trust_not_confirmed\""), view)
            assertTrue(view.contains("\"errorCode\":\"credential_unavailable\""), view)
            assertTrue(view.contains("\"errorCode\":\"binding_not_unique\""), view)
            assertTrue(view.contains("\"state\":\"UNAVAILABLE\""), view)
            assertTrue(view.contains("\"groups\":[{\"id\":\"1\"},{\"id\":\"2\"},{\"id\":\"3\"},{\"id\":\"4\"}]"), view)
        } finally {
            f.close()
        }
    }
}
