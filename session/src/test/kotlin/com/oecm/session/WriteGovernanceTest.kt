/*
 * OECM — session (test)
 * 写记账的两处 [待验] 缺口 + §9.1 的 who 三要素（HANDOFF §4.2 的证据）
 *
 * ============================================================================
 * 这批断言针对的是"**不确定的事被当成确定的事**"这一类失效
 * ============================================================================
 * 交接记录 §4.2 点名两处：
 *  1. `confirm-timeout` 的具体取值未验；**用空 `<commit/>` 确认 pending
 *     是否被设备接受未验**。
 *     若只把这句话写在注释里，真机上一旦被拒，现场表现是"每次创建都要
 *     等一个超时窗口"，而代码里没有任何地方记录'我们依赖了一个未验证形态'。
 *     故这里断言：被拒必须与"已过期/无 pending"**分开报告**，且 pending 必须保留。
 *  2. DELETE 的软件回滚做不到真正的恢复（只清 candidate）。
 *     若把它报成 ROLLED_BACK，上层会认为"没造成影响、可安全重试"，
 *     而真相是数据可能已经不在设备上了。故这里断言这个区别在返回值和审计里可见。
 * ============================================================================
 */
package com.oecm.session

import com.oecm.plugin.Rpc
import com.oecm.southbound.model.DeviceRef
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

class WriteGovernanceTest {
    private val subject = WriteSubject.Plugin("cross-plugin", "job-42")

    private fun createRequest(
        d: DeviceRef,
        backupPaths: List<String> = emptyList(),
    ) = WriteRequest(
        device = d,
        action = "cross.add",
        kind = WriteKind.CREATE,
        payload = "<cross><src-port>PORT-1-1-1</src-port><dst-port>PORT-1-1-2</dst-port></cross>",
        subject = subject,
        backupPaths = backupPaths,
    )

    private fun deleteRequest(d: DeviceRef) =
        WriteRequest(
            device = d,
            action = "cross.delete",
            kind = WriteKind.DELETE,
            subject = subject,
            deletePaths = listOf("cross-1-1-1-2"),
            backupPaths = listOf("cross-1-1-1-2"),
        )

    private fun wireIds(received: List<Rpc>): List<Long> =
        received.flatMap { rpc ->
            Regex("""message-id="(\d+)"""").findAll(rpc.xml).map { it.groupValues[1].toLong() }.toList()
        }

    // ========================================================================
    // 缺口 1：确认报文形态 [待验]（§11.1 A6）
    // ========================================================================

    @Test
    @DisplayName("§11.1 A6 [待验] 设备拒绝确认报文：与'已过期/无 pending'分开报告，且 pending 必须保留")
    fun deviceRejectedConfirmIsDistinguishedAndPendingIsKept() =
        runBlocking {
            val fake = DeviceRejectingPlainCommit(dev("OXC-REJ"))
            val host = FakeDeviceHost(mapOf(fake.device to fake))
            val arbiter = SessionArbiter(host.factory, SessionConfig.DEFAULT)
            val audit = InMemoryWriteAuditSink()
            val channel = WriteChannel(arbiter, audit)

            assertEquals(WriteResult.Outcome.PENDING_CONFIRMED, channel.write(createRequest(fake.device)).outcome)
            val before = fake.received.size

            val outcome = channel.confirmDetailed(fake.device, subject)

            assertEquals(
                ConfirmOutcome.DEVICE_REJECTED,
                outcome,
                "空 <commit/> 被设备拒绝必须能被识别 —— 若合并成 false/'failed'，真机上只能靠猜",
            )
            assertTrue(
                fake.received.drop(before).any { it.label == "commit" },
                "确认报文必须真的下发过（否则测的是别的路径）",
            )
            assertTrue(
                channel.hasPending(fake.device),
                "被拒后 pending 必须保留：设备侧 confirmed 仍在计时，忘了它会让下一次 delete 直撞 in-use（§4.6-2）",
            )
            val rec = audit.last()!!
            assertEquals("device_rejected", rec.result, "被拒必须留痕，且不能与 timeout 混为一谈")
            assertTrue(rec.detail.containsKey("error"))
            assertTrue(rec.detail["note"]!!.contains("§11.1 A6"), "必须标注这是未验证形态的现场")

            // 仍然拦住 DELETE：pending 保留的价值就在这里
            assertEquals(WriteResult.Outcome.FAILED, channel.write(deleteRequest(fake.device)).outcome)
            assertEquals(0, fake.inUseRejections.get(), "客户端拒绝 → 设备侧不得出现 in-use 错误")
            arbiter.close()
        }

    @Test
    @DisplayName("§4.6-1 退路策略 AWAIT_AUTO_ROLLBACK：不依赖未验证形态，等自动回滚后重做")
    fun awaitAutoRollbackStrategyDoesNotDependOnUnverifiedShape() =
        runBlocking {
            val clock = AdvanceableClock()
            val fake = FakeNetconfDevice(dev("OXC-A"), clock = clock)
            val host = FakeDeviceHost(mapOf(fake.device to fake))
            val config =
                SessionConfig(
                    confirmedTimeout = Duration.ofSeconds(1),
                    confirmStrategy = ConfirmStrategy.AWAIT_AUTO_ROLLBACK,
                )
            val arbiter = SessionArbiter(host.factory, config, clock = clock)
            val audit = InMemoryWriteAuditSink()
            val channel = WriteChannel(arbiter, audit, clock = clock, config = config)

            assertEquals(WriteResult.Outcome.PENDING_CONFIRMED, channel.write(createRequest(fake.device)).outcome)
            val commitsBefore = fake.plainCommits.get() + fake.confirmedCommits.get()

            val outcome = channel.confirmDetailed(fake.device, subject)

            assertEquals(ConfirmOutcome.AWAIT_AUTO_ROLLBACK, outcome)
            assertEquals(
                commitsBefore,
                fake.plainCommits.get() + fake.confirmedCommits.get(),
                "该策略下不得下发任何 commit 报文（退路的意义正是不依赖那个未验证形态）",
            )
            assertTrue(channel.hasPending(fake.device), "pending 必须保留到超时，否则 delete 会撞 in-use（§4.6-2）")
            assertEquals("await_auto_rollback", audit.last()!!.result, "策略选择也必须留痕")

            // 超时：设备侧自动回滚（§4.6-1），随后写入恢复正常
            clock.advance(Duration.ofSeconds(2))
            val expired = channel.expirePending()
            assertEquals(listOf(fake.device), expired)
            assertFalse(fake.hasLivePending(), "设备侧应已自动回滚")
            assertEquals(
                WriteResult.Outcome.CONFIRMED,
                channel.write(deleteRequest(fake.device)).outcome,
                "自动回滚后 delete 必须恢复可用（这就是退路的收益）",
            )
            arbiter.close()
        }

    // ========================================================================
    // 缺口 2：DELETE 回滚的恢复语义（数据未回填）
    // ========================================================================

    @Test
    @DisplayName("§9.5 DELETE 失败回滚：必须报 ROLLBACK_INCOMPLETE + DATA_NOT_RESTORED，不得冒充'已回滚'")
    fun deleteRollbackIsReportedAsDataNotRestored() =
        runBlocking {
            val fake = DeviceFailingFirstCommit(dev("OXC-FAIL"))
            val host = FakeDeviceHost(mapOf(fake.device to fake))
            val arbiter = SessionArbiter(host.factory, SessionConfig.DEFAULT)
            val audit = InMemoryWriteAuditSink()
            val channel = WriteChannel(arbiter, audit)

            val r = channel.write(deleteRequest(fake.device))

            assertEquals(
                WriteResult.Outcome.ROLLBACK_INCOMPLETE,
                r.outcome,
                "删除类写的回滚只清了 candidate，被删数据没有被回填 —— 必须区别于 ROLLED_BACK",
            )
            assertEquals(RestoreSemantics.DATA_NOT_RESTORED, r.restore)
            assertTrue(r.isDataAtRisk, "上层必须能一眼看出这次失败可能造成了数据丢失")
            assertEquals("rollback_incomplete", audit.last()!!.result, "审计结果须与返回值一致")
            assertEquals("DATA_NOT_RESTORED", audit.last()!!.detail["restore"])
            // 回滚确实执行了（不是只改返回值）
            assertTrue(fake.received.count { it.label == "edit-config-delete" } >= 2, "回滚路径必须真的下发清理报文")
            arbiter.close()
        }

    @Test
    @DisplayName("§9.5 CREATE 失败回滚：候选区清理即复原，报 ROLLED_BACK + CANDIDATE_CLEANED")
    fun createRollbackIsReportedAsCleaned() =
        runBlocking {
            val fake = DeviceFailingFirstCommit(dev("OXC-FAIL"))
            val host = FakeDeviceHost(mapOf(fake.device to fake))
            val arbiter = SessionArbiter(host.factory, SessionConfig.DEFAULT)
            val audit = InMemoryWriteAuditSink()
            val channel = WriteChannel(arbiter, audit)

            val r = channel.write(createRequest(fake.device, backupPaths = listOf("cross")))

            assertEquals(WriteResult.Outcome.ROLLED_BACK, r.outcome, "只新增节点的写，清了 candidate 就是复原")
            assertEquals(RestoreSemantics.CANDIDATE_CLEANED, r.restore)
            assertFalse(r.isDataAtRisk, "创建类失败不构成数据风险（running 从未被改过）")
            assertEquals("rolled_back", audit.last()!!.result, "审计结果须与返回值一致")
            assertEquals("CANDIDATE_CLEANED", audit.last()!!.detail["restore"])
            arbiter.close()
        }

    @Test
    @DisplayName("§9.5 回滚自身失败时状态未知（FAILED + UNKNOWN），仍必须留下审计")
    fun failedRollbackIsReportedAsUnknown() =
        runBlocking {
            val fake = DeviceHardFailingCommit(dev("OXC-HARD"))
            val host = FakeDeviceHost(mapOf(fake.device to fake))
            val arbiter = SessionArbiter(host.factory, SessionConfig.DEFAULT)
            val audit = InMemoryWriteAuditSink()
            val channel = WriteChannel(arbiter, audit)

            val r = channel.write(createRequest(fake.device, backupPaths = listOf("cross")))

            assertEquals(WriteResult.Outcome.FAILED, r.outcome)
            assertEquals(RestoreSemantics.UNKNOWN, r.restore, "回滚没跑成 → 设备侧状态未知，不得报成'已回滚'")
            assertTrue(r.isDataAtRisk)
            assertEquals("failed", audit.last()!!.result)
            assertEquals("UNKNOWN", audit.last()!!.detail["restore"])
            arbiter.close()
        }

    // ========================================================================
    // §9.1 who 之三：message-id 必须真的进报文，才能去设备日志对账
    // ========================================================================

    @Test
    @DisplayName("§9.1 审计里的 message-id 必须与实际下发的报文一致（否则 who 只是个本地序号）")
    fun auditMessageIdsMatchTheWire() =
        runBlocking {
            val fake = fakeDevice("OXC-A")
            val host = FakeDeviceHost(mapOf(fake.device to fake))
            val arbiter = SessionArbiter(host.factory, SessionConfig.DEFAULT)
            val audit = InMemoryWriteAuditSink()
            val channel = WriteChannel(arbiter, audit)

            val r = channel.write(createRequest(fake.device, backupPaths = listOf("cross")))

            assertTrue(
                fake.received.none { it.xml.contains(NetconfXml.MESSAGE_ID_PLACEHOLDER) },
                "下发前必须把分配到的 message-id 填进报文，不得把占位符发出去（设备侧会当成非法 message-id）",
            )
            val onWire = wireIds(fake.received)
            assertEquals(onWire.size, onWire.distinct().size, "同一次写里 message-id 不得重复")
            assertEquals(r.messageIds, onWire, "返回值里的 message-id 必须是真正下发的那几个")
            assertEquals(audit.last()!!.messageIds, onWire, "审计里的 message-id 必须能去设备日志对账")
            assertTrue(onWire.all { it > 0 })
            arbiter.close()
        }

    @Test
    @DisplayName("§9.1 插件自带报文没有 message-id 时必须补上（只替换占位符会漏掉这一路）")
    fun pluginSuppliedRpcWithoutMessageIdGetsOne() {
        // ⚠️ 这条断言对应的正是"审计与设备日志对不上"的窗口：
        //    插件经 ManagedSession.rpc 转发的报文由插件自己写，不带本模块的占位符。
        //    只替换占位符的实现会让这一类报文裸奔（无 message-id），
        //    而 §9.1 的 who 在插件路径上恰恰最需要它。
        val rpc = Rpc(xml = """<rpc><get-status/></rpc>""", label = "read")
        val fixed = NetconfXml.withMessageId(rpc, 42L)
        assertEquals("""<rpc message-id="42"><get-status/></rpc>""", fixed.xml)
        assertFalse(fixed.xml.contains(NetconfXml.MESSAGE_ID_PLACEHOLDER))

        // 调用方自带的 message-id 必须被覆盖：审计记的是仲裁器分配的号，
        // 若报文里留着另一个号，"去设备日志找那条 RPC"就找不到。
        val withOwnId = Rpc(xml = """<rpc message-id="7"><get-status/></rpc>""", label = "read")
        assertEquals(
            """<rpc message-id="42"><get-status/></rpc>""",
            NetconfXml.withMessageId(withOwnId, 42L).xml,
        )

        // 已有的其它属性必须保留（补属性不是重写根元素）
        val withNs =
            Rpc(
                xml = """<rpc xmlns="urn:ietf:params:xml:ns:netconf:base:1.0"><get-status/></rpc>""",
            )
        assertTrue(
            NetconfXml
                .withMessageId(
                    withNs,
                    1L,
                ).xml
                .startsWith("""<rpc xmlns="urn:ietf:params:xml:ns:netconf:base:1.0" message-id="1">"""),
        )

        // 报文体里出现的 "message-id" 字样（例如被配置的节点名）不得被改写：
        // 改它就等于越权修改业务报文。
        val bodyMention = Rpc(xml = """<rpc><get-config><filter><message-id-holder/></filter></get-config></rpc>""")
        val fixedBody = NetconfXml.withMessageId(bodyMention, 9L).xml
        assertTrue(fixedBody.startsWith("""<rpc message-id="9">"""))
        assertTrue(fixedBody.contains("<message-id-holder/>"), "正文里的同名字符串不得被改写")

        // 不是 <rpc> 形态的片段原样返回：本模块不为非 NETCONF 报文凭空造根元素
        val fragment = Rpc(xml = """<get-status/>""")
        assertEquals("""<get-status/>""", NetconfXml.withMessageId(fragment, 3L).xml)

        // 本模块自己生成的报文走占位符路径，结果与注入路径一致
        assertEquals(
            """<rpc message-id="42" xmlns="${NetconfXml.BASE_NS}"><commit/></rpc>""",
            NetconfXml.withMessageId(NetconfXml.plainCommit(), 42L).xml,
        )
    }

    @Test
    @DisplayName("§9.1 受管会话：谁（会话 id + message-id）可被核心审计取到；失败那次也要取得到")
    fun managedSessionExposesWhoTripleForAudit() =
        runBlocking {
            val fake = fakeDevice("OXC-A")
            val host = FakeDeviceHost(mapOf(fake.device to fake))
            val arbiter = SessionArbiter(host.factory, SessionConfig.DEFAULT)
            val registry = ManagedResourceRegistry()
            val channel = WriteChannel(arbiter, InMemoryWriteAuditSink())
            val sessions = ManagedSessionFactory(arbiter, registry, channel)

            val lease = sessions.acquire("plugin-A", fake.device, "巡检读取") as ManagedSessionFacade
            lease.rpc(Rpc(xml = "<rpc><get-config><source><running/></source></get-config></rpc>", label = "read"))

            val call = lease.lastCall()
            assertNotNull(call, "核心适配层必须能在插件下发之后取到 who 的会话 id 与 message-id")
            assertEquals(lease.sessionId, call!!.sessionId, "门面暴露的 sessionId 必须就是那次调用用的会话")
            assertTrue(call.messageId > 0)
            assertTrue(
                wireIds(fake.received).contains(call.messageId),
                "取到的 message-id 必须是设备侧真的看到过的那个",
            )

            // 失败的一次：装配层仍要能取到 who（异常替代了返回值，但审计仍要能对账）
            val before = lease.sessionId
            runCatching { lease.rpc(Rpc(xml = "<rpc><get-status/></rpc>", label = "unknown-rpc")) }
            assertTrue(arbiter.currentSessionId(fake.device) == null, "失败后该设备会话已被丢弃")
            val afterFailure = lease.lastCall()
            assertNotNull(afterFailure, "失败那次也必须留下调用凭证")
            assertEquals(before, afterFailure!!.sessionId, "丢弃后门面必须回退到那次的会话 id，而不是报 'none'")
            assertNotEquals("none", lease.sessionId, "会话 id 不得因失败而变成不可对账的值")
            arbiter.close()
        }
}

/** 只拒绝普通 `commit`（模拟：设备不接受空 `<commit/>` 作为确认）的假设备。 */
private class DeviceRejectingPlainCommit(
    device: DeviceRef,
) : FakeNetconfDevice(device) {
    override fun handle(rpc: Rpc): FakeNetconfDevice.ReplyOrError =
        if (rpc.label == "commit") {
            received.add(rpc)
            FakeNetconfDevice.ReplyOrError.Error("unknown element <commit/>（模拟设备拒绝确认报文）")
        } else {
            super.handle(rpc)
        }
}

/** 只在**第一次** commit 阶段失败的假设备：让回滚路径（含 commit）能够成功走完。 */
private class DeviceFailingFirstCommit(
    device: DeviceRef,
) : FakeNetconfDevice(device) {
    private val commits = AtomicInteger(0)

    override fun handle(rpc: Rpc): FakeNetconfDevice.ReplyOrError {
        val isCommit = rpc.label == "commit" || rpc.label == "commit-confirmed"
        if (isCommit && commits.incrementAndGet() == 1) {
            received.add(rpc)
            return FakeNetconfDevice.ReplyOrError.Error("模拟：首次 commit 失败")
        }
        return super.handle(rpc)
    }
}

/** commit 阶段恒失败（回滚自身的 commit 也失败）的假设备。 */
private class DeviceHardFailingCommit(
    device: DeviceRef,
) : FakeNetconfDevice(device) {
    override fun handle(rpc: Rpc): FakeNetconfDevice.ReplyOrError {
        val outcome = super.handle(rpc)
        return if (rpc.label == "commit" || rpc.label == "commit-confirmed") {
            FakeNetconfDevice.ReplyOrError.Error("模拟：commit 阶段失败")
        } else {
            outcome
        }
    }
}
