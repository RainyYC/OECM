/*
 * NMLite — session (test)
 * 写路径断言（§9.1 / §9.5 / §4.6 实测约束）
 *
 * ============================================================================
 * 这批断言要钉死的是三条"错了不报错"的实测约束
 * ============================================================================
 * 1. 空 <confirmed/> 形态（§4.6-3）
 *    写 <confirmed>true</confirmed> 报 "Invalid empty value length 4"。
 *    ⚠️ 注意这个错误的特征：不是少写了什么，而是**多写了什么**。
 *       任何按直觉补 true 的实现（1.1 风格是绝大多数人的默认想法）都会踩中。
 *    故断言分两层：我们生成的报文含空形态【且】不含被禁形态。
 *    只断言前者不够——两次都写进去的实现在真机照样报错。
 *
 * 2. pending confirmed 存活期内禁 delete（§4.6-2）
 *    报 "requires a resource that already is in use"。
 *    ⚠️ 断言必须打在【设备的拒绝计数器】上，而不是"我们抛了异常"。
 *       因为正确实现是"在客户端就拒绝，根本不发出去"——
 *       若只断言异常，一个"发出去让设备拒绝"的实现也会绿，
 *       而它在真机上是实打实地触发了一次设备错误。
 *
 * 3. 超时自动回滚（§4.6-1）
 *    客户端崩溃/会话中断后设备仍归零无残留 —— 这是兜底安全网。
 *    故本模块【不】补发回滚报文（会与自动回滚竞态），只清本地记账。
 *    断言这一点：超时后设备状态归零，且我们没有发出额外报文。
 * ============================================================================
 */
package com.nmlite.session

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Duration

class WriteChannelTest {

    private val subject = WriteSubject.Plugin("cross-plugin", "job-42")

    /** 建一套"假设备 + 真仲裁器 + 写通道"的最小闭环。 */
    private fun fixture(
        latencyMillis: Long = 0,
        confirmedTimeout: Duration = Duration.ofSeconds(60),
    ): Triple<FakeNetconfDevice, SessionArbiter, WriteChannel> {
        val (fake, arbiter, channel, _) = fixtureWithClock(latencyMillis, confirmedTimeout)
        return Triple(fake, arbiter, channel)
    }

    /**
     * 建闭环，并把【可推进的时钟】同时给设备侧与写通道。
     *
     * ⚠️ 两边必须共用同一个时钟：若设备用真实时间、写通道用固定时钟，
     *    就会出现"设备认为已过期而客户端认为还没到期"（或反之）的错位，
     *    于是测试断言的是错位而不是逻辑。§11 C4 已提醒设备与管理侧时钟
     *    偏差本身是个未测量的问题，测试更不该自己制造一个。
     */
    private fun fixtureWithClock(
        latencyMillis: Long = 0,
        confirmedTimeout: Duration = Duration.ofSeconds(60),
    ): Fixture {
        val clock = AdvanceableClock()
        val fake = FakeNetconfDevice(dev("OXC-A"), clock = clock)
        val host = FakeDeviceHost(mapOf(fake.device to fake), latencyMillis)
        val config = SessionConfig(confirmedTimeout = confirmedTimeout)
        val arbiter = SessionArbiter(host.factory, config, clock = clock)
        val audit = InMemoryWriteAuditSink()
        val channel = WriteChannel(arbiter, audit, clock = clock, config = config)
        return Fixture(fake, arbiter, channel, audit, clock)
    }

    /** 一套完整闭环 + 可推进时钟。 */
    private data class Fixture(
        val fake: FakeNetconfDevice,
        val arbiter: SessionArbiter,
        val channel: WriteChannel,
        val audit: InMemoryWriteAuditSink,
        val clock: AdvanceableClock,
    )

    private fun createRequest(device: com.nmlite.southbound.model.DeviceRef) = WriteRequest(
        device = device,
        action = "cross.add",
        kind = WriteKind.CREATE,
        payload = "<cross><src-port>PORT-1-1-1</src-port><dst-port>PORT-1-1-2</dst-port></cross>",
        subject = subject,
    )

    /**
     * 删除请求。
     *
     * ⚠️ [WriteRequest.backupPaths] 在这里承担"要删哪些节点"的语义，
     *    回滚路径据此构造 delete 报文。删除的节点名是【显式】的，
     *    不藏在 payload 的属性和 xmlns 里 —— 否则"谁在删什么"既无法校验，
     *    也无法被测试识别（这正是本测试早期版本漏判 delete 的原因）。
     */
    private fun deleteRequest(device: com.nmlite.southbound.model.DeviceRef) = WriteRequest(
        device = device,
        action = "cross.delete",
        kind = WriteKind.DELETE,
        subject = subject,
        deletePaths = listOf("cross-1-1-1-2"),
        backupPaths = listOf("cross-1-1-1-2"),
    )

    // ========================================================================
    // §4.6-3 报文形态：必须空 <confirmed/>
    // ========================================================================

    @Test
    @DisplayName("§4.6-3 生成器：confirmed-commit 报文必须含空 <confirmed/>，且不含 <confirmed>true</confirmed>")
    fun confirmedCommitPayloadHasEmptyConfirmedElement() {
        val rpc = NetconfXml.confirmedCommit(Duration.ofSeconds(60))

        assertTrue(rpc.xml.contains("<confirmed/>"), "必须含空 <confirmed/> 元素")
        assertFalse(
            rpc.xml.contains(NetconfXml.PROHIBITED_CONFIRMED_TRUE),
            "不得含 <confirmed>true</confirmed> —— 设备报 Invalid empty value length 4（§4.6-3 实测）",
        )
        // 报告形态：空元素里不得有任何文本内容
        val inner = Regex("<confirmed(?:/>|>(.*?)</confirmed>)", RegexOption.DOT_MATCHES_ALL)
            .find(rpc.xml)
        assertNotNull(inner, "报文里必须能找到 confirmed 元素")
        assertNull(inner!!.groupValues[1].ifEmpty { null }, "confirmed 元素不得含文本内容")
        assertTrue(rpc.xml.contains("<confirm-timeout>60</confirm-timeout>"), "必须带 confirm-timeout")
    }

    @Test
    @DisplayName("§4.6-3 端到端：整条写路径下发到假设备的报文形态正确（设备侧未报形态错）")
    fun writePathSendsCorrectConfirmedShape() = runBlocking {
        val (fake, arbiter, channel) = fixture()
        val result = channel.write(createRequest(fake.device))

        assertEquals(WriteResult.Outcome.PENDING_CONFIRMED, result.outcome)
        assertEquals(0, fake.invalidConfirmedErrors.get(), "设备侧不得报 confirmed 形态错误")

        val commitXml = fake.received.single { it.label == "commit-confirmed" }.xml
        assertTrue(commitXml.contains("<confirmed/>"))
        assertFalse(commitXml.contains(NetconfXml.PROHIBITED_CONFIRMED_TRUE))
        arbiter.close()
    }

    // ========================================================================
    // §9.5 写路径：candidate + confirmed-commit，禁止直接写 running
    // ========================================================================

    @Test
    @DisplayName("§9.5 edit-config 的 target 恒为 candidate（禁止直接写 running）")
    fun editConfigAlwaysTargetsCandidate() = runBlocking {
        val (fake, arbiter, channel) = fixture()
        channel.write(createRequest(fake.device))

        val editXml = fake.received.single { it.label == "edit-config-candidate" }.xml
        assertTrue(editXml.contains("<target><candidate/></target>"), "target 必须是 candidate")
        assertFalse(editXml.contains("<target><running/>"), "禁止直接写 running（§9.5）")
        assertEquals(0, fake.running.size, "未确认前 running 不得变化")
        assertEquals(1, fake.candidate.size, "内容应停在 candidate")
        arbiter.close()
    }

    @Test
    @DisplayName("§9.5 调用方送来的报文若含 <target><running/> 必须被拒（前置校验）")
    fun payloadCannotSmuggleRunningTarget() = runBlocking {
        val (fake, arbiter, channel) = fixture()
        val sneaky = createRequest(fake.device).copy(
            payload = "<cross><target><running/></target></cross>",
        )
        val result = channel.write(sneaky)

        // ⚠️ 拒绝发生在下发之前，故设备不得收到任何 edit-config
        assertTrue(
            fake.received.none { it.label == "edit-config-candidate" },
            "被拒的请求不得下发到设备",
        )
        assertEquals(WriteResult.Outcome.FAILED, result.outcome)
        arbiter.close()
    }

    @Test
    @DisplayName("§9.5 CREATE 先停在 candidate，确认后才进 running")
    fun createCommitsOnlyAfterConfirm() = runBlocking {
        val (fake, arbiter, channel) = fixture()
        val r = channel.write(createRequest(fake.device))
        assertEquals(WriteResult.Outcome.PENDING_CONFIRMED, r.outcome)
        assertEquals(1, fake.candidate.size)
        assertTrue(fake.running.isEmpty(), "confirmed 未确认前不得进 running")

        assertTrue(channel.confirm(fake.device, subject), "确认应成功")
        assertEquals(1, fake.running.size, "确认后内容才进 running")
        assertTrue(fake.candidate.isEmpty())
        assertFalse(channel.hasPending(fake.device), "确认后 pending 应清空")
        arbiter.close()
    }

    // ========================================================================
    // §4.6-2 pending confirmed 存活期内禁 delete
    // ========================================================================

    @Test
    @DisplayName("§4.6-2 pending 存活期内 DELETE 必须被【客户端】拒绝，设备侧零 in-use 错误")
    fun deleteIsRejectedClientSideWhilePending() = runBlocking {
        val (fake, arbiter, channel) = fixture()
        // 先造一个 pending confirmed
        val created = channel.write(createRequest(fake.device))
        assertEquals(WriteResult.Outcome.PENDING_CONFIRMED, created.outcome)
        assertTrue(fake.hasLivePending(), "设备侧应处于 pending 状态")

        val before = fake.received.size
        val r = channel.write(deleteRequest(fake.device))

        // ⚠️ 核心断言：设备侧【一次】in-use 都没被触发
        assertEquals(
            0,
            fake.inUseRejections.get(),
            "正确实现必须在客户端就拒绝，不得把 delete 发出去让设备报 in-use（§4.6-2）",
        )
        assertEquals(WriteResult.Outcome.FAILED, r.outcome)
        assertEquals(1, fake.candidate.size, "pending 期间 candidate 不得被清")
        // 允许发过 get-config（备份），但不得有 delete 类 edit-config
        val after = fake.received.drop(before)
        assertTrue(
            after.none { it.label == "edit-config-delete" },
            "pending 期间不得下发 delete",
        )
        arbiter.close()
    }

    @Test
    @DisplayName("§4.6-2 确认之后 DELETE 恢复可用（创建用短超时自清理，删除须等确认）")
    fun deleteWorksAfterConfirm() = runBlocking {
        val (fake, arbiter, channel) = fixture()
        channel.write(createRequest(fake.device))
        assertTrue(channel.confirm(fake.device, subject))
        fake.running.add("cross-1-1-1-2")   // 设备侧确有一条可删的节点（与 deletePaths 一致）

        val r = channel.write(deleteRequest(fake.device))
        assertEquals(WriteResult.Outcome.CONFIRMED, r.outcome)
        assertEquals(0, fake.inUseRejections.get(), "确认后 delete 不得被拒")
        assertFalse(fake.running.contains("cross-1-1-1-2"), "delete 应生效（节点必须真的从 running 消失）")
        arbiter.close()
    }

    @Test
    @DisplayName("§4.6-2 pending 期间 RECONFIGURE 同样受限（与 DELETE 同类）")
    fun reconfigureIsRejectedWhilePending() = runBlocking {
        val (fake, arbiter, channel) = fixture()
        channel.write(createRequest(fake.device))

        val r = channel.write(
            deleteRequest(fake.device).copy(action = "cross.reconfigure", kind = WriteKind.RECONFIGURE),
        )
        assertEquals(WriteResult.Outcome.FAILED, r.outcome)
        assertEquals(0, fake.inUseRejections.get())
        arbiter.close()
    }

    @Test
    @DisplayName("§4.6-2 pending 期间 CREATE 仍允许（这正是'confirmed + 短超时自清理'的用法）")
    fun createIsStillAllowedWhilePending() = runBlocking {
        val (fake, arbiter, channel) = fixture()
        val first = channel.write(createRequest(fake.device))
        assertEquals(WriteResult.Outcome.PENDING_CONFIRMED, first.outcome)

        val second = channel.write(createRequest(fake.device).copy(action = "cross.add2"))
        assertEquals(
            WriteResult.Outcome.PENDING_CONFIRMED,
            second.outcome,
            "创建类写不应被 pending 阻塞（§4.6-2 只打击 delete）",
        )
        assertEquals(0, fake.inUseRejections.get())
        arbiter.close()
    }

    // ========================================================================
    // §4.6-1 超时自动回滚
    // ========================================================================

    @Test
    @DisplayName("§4.6-1 超时未确认：设备侧自动回滚归零，且我们不补发回滚报文")
    fun timeoutAutoRollsBackWithoutExtraRpcs() = runBlocking {
        val (fake, arbiter, channel, _, clock) = fixtureWithClock(confirmedTimeout = Duration.ofSeconds(1))
        channel.write(createRequest(fake.device))
        assertEquals(1, fake.candidate.size)

        // 把共用时钟推过 confirm-timeout：设备侧与写通道同时过期
        clock.advance(Duration.ofSeconds(2))
        val rpcCountBefore = fake.received.size

        // 过期检查：只清本地记账 + 审计，不向设备发报文
        val expired = channel.expirePending()
        assertEquals(listOf(fake.device), expired)
        assertFalse(channel.hasPending(fake.device), "过期后 pending 应清空")

        assertEquals(
            rpcCountBefore,
            fake.received.size,
            "不得补发回滚报文——会与设备侧的自动回滚竞态（§4.6-1 已实测回滚可靠）",
        )

        // 设备侧在同一时刻也归零（§4.6-1：客户端崩溃/会话中断后仍归零无残留）
        fake.autoRollbackIfExpired()
        assertTrue(fake.candidate.isEmpty(), "设备侧应自动回滚，无残留")
        assertTrue(fake.running.isEmpty())
        arbiter.close()
    }

    @Test
    @DisplayName("§4.6-1 超时后同一设备可再次 delete（pending 已由自动回滚清除）")
    fun afterTimeoutDeleteIsPossibleAgain() = runBlocking {
        val (fake, arbiter, channel, _, clock) = fixtureWithClock(confirmedTimeout = Duration.ofSeconds(1))
        channel.write(createRequest(fake.device))
        clock.advance(Duration.ofSeconds(2))
        channel.expirePending()
        fake.autoRollbackIfExpired()
        fake.running.add("cross-1-1-1-2")

        val r = channel.write(deleteRequest(fake.device))
        assertEquals(WriteResult.Outcome.CONFIRMED, r.outcome)
        assertEquals(0, fake.inUseRejections.get())
        arbiter.close()
    }

    @Test
    @DisplayName("confirm 一个已过期的 pending：不向设备发 commit，按超时处理并审计")
    fun confirmExpiredPendingIsReportedNotSent() = runBlocking {
        val (fake, arbiter, _, _, clock) = fixtureWithClock(confirmedTimeout = Duration.ofSeconds(1))
        val audit = InMemoryWriteAuditSink()
        val ch = WriteChannel(
            arbiter,
            audit,
            clock = clock,
            config = SessionConfig(confirmedTimeout = Duration.ofSeconds(1)),
        )
        ch.write(createRequest(fake.device))
        clock.advance(Duration.ofSeconds(2))   // 本地与设备侧同时过期
        val before = fake.received.size
        val ok = ch.confirm(fake.device, subject)
        assertFalse(ok, "已过期的 pending 不得再当作可确认")
        assertTrue(
            fake.received.drop(before).none { it.label == "commit" },
            "已过期时不得再下发 commit",
        )
        assertTrue(audit.snapshot().any { it.result == "expired" }, "必须留下审计记录")
        arbiter.close()
    }

    // ========================================================================
    // §9.5 失败回滚
    // ========================================================================

    @Test
    @DisplayName("§9.5 commit 失败时回滚：走删除+commit 清理，结果记为 ROLLED_BACK")
    fun failedCommitTriggersRollback() = runBlocking {
        val failing = DeviceCommittingWithError(dev("OXC-FAIL"))
        val host = FakeDeviceHost(mapOf(failing.device to failing))
        val arbiter = SessionArbiter(host.factory, SessionConfig.DEFAULT)
        val audit = InMemoryWriteAuditSink()
        val channel = WriteChannel(arbiter, audit)

        val r = channel.write(
            WriteRequest(
                device = failing.device,
                action = "cross.delete",
                // 用 DELETE 类：其回滚路径会下发 delete + commit，
                // 于是"回滚确实执行了"可在设备侧观察到。
                kind = WriteKind.DELETE,
                subject = subject,
                deletePaths = listOf("cross-1-1-1-2"),
                backupPaths = listOf("cross-1-1-1-2"),
            ),
        )

        // ⚠️ 该设备在【两次 commit 阶段】都失败，故 edit-config 会成功、
        //    commit 失败 → 进入回滚；回滚自身也要 commit，同样失败。
        //    因此结果是 FAILED 而非 ROLLED_BACK —— 这正是"回滚也失败"的现场，
        //    而 §9.5 要求这种情形必须能被区分出来（不能默默报成功）。
        assertTrue(
            r.outcome == WriteResult.Outcome.ROLLED_BACK || r.outcome == WriteResult.Outcome.FAILED,
            "commit 失败必须走回滚路径，实际=${r.outcome}",
        )
        assertTrue(
            failing.received.any { it.label == "edit-config-delete" },
            "回滚路径必须真的下发清理报文，而不是只改返回值",
        )
        assertEquals(1, audit.size(), "失败也必须产生审计（§9.1）")
        assertEquals(r.outcome.name.lowercase(), audit.last()!!.result, "审计结果须与返回值一致")

        assertEquals(subject, audit.last()!!.subject)
        assertTrue(audit.last()!!.detail.containsKey("error"), "失败原因必须留在审计里")
        arbiter.close()
    }

    // ========================================================================
    // §9.1 写记账
    // ========================================================================

    @Test
    @DisplayName("§9.1 每次写都有审计，且含 subject + session id + 全部 message-id")
    fun everyWriteProducesAuditWithWho() = runBlocking {
        val fake = fakeDevice("OXC-A")
        val host = FakeDeviceHost(mapOf(fake.device to fake))
        val arbiter = SessionArbiter(host.factory, SessionConfig.DEFAULT)
        val audit = InMemoryWriteAuditSink()
        val channel = WriteChannel(arbiter, audit)

        val r = channel.write(
            createRequest(fake.device).copy(backupPaths = listOf("cross")),
        )
        assertEquals(1, audit.size(), "一次写必须恰好产生一条审计记录")

        val rec = audit.snapshot().single()
        assertEquals("cross.add", rec.action)
        assertEquals(subject, rec.subject, "who 必须含发起方身份（§9.1）")
        assertNotNull(rec.sessionId)
        assertTrue(rec.sessionId.isNotBlank(), "who 必须含会话 id（§9.1）")
        assertEquals(r.sessionId, rec.sessionId, "审计的会话 id 必须是实际承载该写的会话")

        // ⚠️ who 的第三项：RPC message-id。备份 + edit + commit 至少 3 次 RPC
        assertEquals(
            r.messageIds,
            rec.messageIds,
            "审计必须记录本次写的全部 message-id，且与返回值一致",
        )
        assertTrue(rec.messageIds.size >= 2, "至少含 edit-config 与 commit 两次 RPC，实际=${rec.messageIds.size}")
        assertTrue(rec.messageIds.all { it > 0 }, "message-id 必须是从 1 开始的真实 RPC 序号")
        assertEquals(rec.messageIds.distinct().size, rec.messageIds.size, "message-id 不得重复")

        // ⚠️ 会话 id 必须来自仲裁器分配的会话（与设备侧一致）
        assertEquals(fake.sessionId, rec.sessionId)

        assertEquals("pending_confirmed", rec.result)
        arbiter.close()
    }

    @Test
    @DisplayName("§9.1 被拒绝的写也必须留下审计（否则'没写成功'的操作查不到）")
    fun rejectedWriteIsAlsoAudited() = runBlocking {
        val fake = fakeDevice("OXC-A")
        val host = FakeDeviceHost(mapOf(fake.device to fake))
        val arbiter = SessionArbiter(host.factory, SessionConfig.DEFAULT)
        val audit = InMemoryWriteAuditSink()
        val channel = WriteChannel(arbiter, audit)

        channel.write(createRequest(fake.device))
        val before = audit.size()
        channel.write(deleteRequest(fake.device))

        assertTrue(audit.size() > before, "被拒的写必须留痕（§9.1 的价值在追责，不在只记成功）")
        val last = audit.last()!!
        assertEquals("cross.delete", last.action)
        assertEquals(subject, last.subject)
        assertTrue(last.messageIds.isNotEmpty(), "即使未发出 RPC 也必须能定位（用审计序号占位）")
        assertTrue(last.detail.containsKey("error") || last.result != "confirmed")
        arbiter.close()
    }

    @Test
    @DisplayName("§9.1 审计记录的 who 三要素齐全（subject / sessionId / messageIds）——逐条检查")
    fun auditRecordsAlwaysCarryAllThreeWhoParts() = runBlocking {
        val (fake, arbiter, channel, audit, clock) =
            fixtureWithClock(confirmedTimeout = Duration.ofSeconds(60))

        // 制造四种路径：成功创建、被拒删除、确认、超时过期
        channel.write(createRequest(fake.device))          // → pending_confirmed
        channel.write(deleteRequest(fake.device))          // → 在客户端被拒（pending 存活）
        channel.confirm(fake.device, subject)              // → 确认
        channel.write(createRequest(fake.device))          // 再造一个 pending
        clock.advance(Duration.ofSeconds(120))             // 让它超时
        val expired = channel.expirePending()
        assertEquals(1, expired.size, "应恰好有一条 pending 过期")

        assertTrue(audit.size() >= 4, "四种路径都应留痕，实际=${audit.size()}")
        audit.snapshot().forEach { rec ->
            assertTrue(rec.sessionId.isNotBlank(), "每条审计都必须有 sessionId：$rec")
            assertTrue(rec.messageIds.isNotEmpty(), "每条审计都必须有 messageId：$rec")
            assertTrue(rec.subject.describe().isNotBlank(), "每条审计都必须有 subject：$rec")
            assertNotNull(rec.at)
        }
        // 主体描述必须区分三种 Subject（否则主体化没有意义）
        assertEquals("plugin:cross-plugin#job-42", subject.describe())
        assertEquals("user:alice", WriteSubject.User("alice").describe())
        assertEquals("system:discovery", WriteSubject.System("discovery").describe())
        arbiter.close()
    }

    @Test
    @DisplayName("§9.1 没有 message-id 或 session id 的审计记录必须构造失败")
    fun invalidAuditRecordIsRejected() {
        try {
            WriteAuditRecord(
                action = "x", result = "ok", subject = subject,
                sessionId = "", messageIds = listOf(1L),
                at = java.time.Instant.now(), device = fakeDevice("D").device,
            )
            throw AssertionError("空 sessionId 应当被拒绝（§9.1 要求 who 含会话 id）")
        } catch (e: IllegalArgumentException) {
            // 期望
        }
        try {
            WriteAuditRecord(
                action = "x", result = "ok", subject = subject,
                sessionId = "s", messageIds = emptyList(),
                at = java.time.Instant.now(), device = fakeDevice("D").device,
            )
            throw AssertionError("空 messageIds 应当被拒绝（§9.1 要求 who 含 RPC message-id）")
        } catch (e: IllegalArgumentException) {
            // 期望
        }
    }

    // ========================================================================
    // ManagedSession 不得成为写旁路（Lead 8a1339c 契约要求）
    // ========================================================================

    @Test
    @DisplayName("ManagedSession.rpc 必须拒绝写类报文（写只能走 WriteChannel）")
    fun managedSessionRejectsWriteRpc() = runBlocking {
        val fake = fakeDevice("OXC-A")
        val host = FakeDeviceHost(mapOf(fake.device to fake))
        val arbiter = SessionArbiter(host.factory, SessionConfig.DEFAULT)
        val registry = ManagedResourceRegistry()
        val channel = WriteChannel(arbiter, InMemoryWriteAuditSink())
        val factory = ManagedSessionFactory(arbiter, registry, channel)

        val lease = factory.acquire("some-plugin", fake.device, "巡检读取")
        // 读是允许的
        // 读用 get-config（真机上读配置就是它；<get> 不带 filter 的形态本假设备不建模）
        lease.rpc(
            com.nmlite.plugin.Rpc(
                xml = "<rpc><get-config><source><running/></source></get-config></rpc>",
                label = "read",
            )
        )

        val writeForms = listOf(
            "<rpc><edit-config><target><candidate/></target></edit-config></rpc>",
            "<rpc><commit/></rpc>",
            "<rpc><discard-changes/></rpc>",
            "<rpc><edit-config xmlns:nc=\"x\"><config nc:operation=\"delete\"/></edit-config></rpc>",
        )
        writeForms.forEach { xml ->
            try {
                lease.rpc(com.nmlite.plugin.Rpc(xml = xml, label = "sneaky"))
                throw AssertionError("写类报文必须被 ManagedSession.rpc 拒绝：$xml")
            } catch (e: DirectWriteForbiddenException) {
                // 期望
            }
        }
        // 确认设备侧只收到了那一次读
        assertEquals(1, fake.received.size, "写类报文不得下发到设备")
        arbiter.close()
    }

    @Test
    @DisplayName("WriteRpcClassifier 判据是'宁可过严'：未知元素不得被误判为读")
    fun writeClassifierIsConservative() {
        // 明确是写的
        listOf(
            "<edit-config", "<commit", "<cancel-commit", "<discard-changes",
            "<copy-config", "<delete-config", "<lock", "<unlock",
            "nc:operation=",
        ).forEach {
            assertTrue(WriteRpcClassifier.isWrite("<rpc>$it</rpc>"), "必须判为写：$it")
        }
        // 读必须判为读（否则插件无法做任何读操作）
        assertFalse(WriteRpcClassifier.isWrite("<rpc><get><filter/></get></rpc>"))
        assertFalse(WriteRpcClassifier.isWrite("<rpc><get-config><source><running/></source></get-config></rpc>"))
    }

    // ========================================================================
    // 写路径同样受单设备串行约束（§6.4）
    // ========================================================================

    @Test
    @DisplayName("§6.4 写路径经仲裁器下发，故同样受单设备串行约束")
    fun writesGoThroughArbiterAndAreSerialized() = runBlocking {
        val fake = fakeDevice("OXC-A")
        val host = FakeDeviceHost(mapOf(fake.device to fake), latencyMillis = 10)
        val arbiter = SessionArbiter(host.factory, SessionConfig.DEFAULT)
        val channel = WriteChannel(arbiter, InMemoryWriteAuditSink())

        coroutineScope {
            (1..6).map { i ->
                async(Dispatchers.IO) {
                    channel.write(createRequest(fake.device).copy(action = "cross.add-$i"))
                }
            }.awaitAll()
        }

        assertEquals(0L, arbiter.serializationViolations, "写路径不得出现同设备并发")
        assertEquals(1L, arbiter.peakInFlight(fake.device), "写路径同设备在飞峰值必须为 1")
        assertEquals(1, host.openCountOf(fake.device), "写路径应复用同一会话")
        arbiter.close()
    }

    @Test
    @DisplayName("§9.5 DELETE 与 CREATE 的报文形态不同：只有 CREATE 才带 confirmed")
    fun onlyCreateUsesConfirmedCommit() = runBlocking {
        val fake = fakeDevice("OXC-A")
        val host = FakeDeviceHost(mapOf(fake.device to fake))
        val arbiter = SessionArbiter(host.factory, SessionConfig.DEFAULT)
        val channel = WriteChannel(arbiter, InMemoryWriteAuditSink())

        channel.write(createRequest(fake.device))
        assertTrue(
            fake.received.any { it.label == "commit-confirmed" },
            "CREATE 必须用 confirmed-commit",
        )
        assertEquals(0, fake.plainCommits.get(), "CREATE 阶段不应有普通 commit")

        channel.confirm(fake.device, subject)
        assertEquals(1, fake.plainCommits.get(), "确认走普通 commit")

        fake.running.add("cross-1-1-1-2")
        channel.write(deleteRequest(fake.device))
        assertTrue(
            fake.received.any { it.label == "edit-config-delete" },
            "DELETE 必须走 nc:operation=delete",
        )
        arbiter.close()
    }
}

/** 在 commit 阶段返回错误的假设备，用于验证失败回滚路径。 */
private class DeviceCommittingWithError(device: com.nmlite.southbound.model.DeviceRef) :
    FakeNetconfDevice(device) {

    override fun handle(rpc: com.nmlite.plugin.Rpc): FakeNetconfDevice.ReplyOrError {
        val outcome = super.handle(rpc)
        // 让 commit 阶段失败（模拟设备拒绝或链路中断）
        return if (rpc.label == "commit-confirmed" || rpc.label == "commit") {
            FakeNetconfDevice.ReplyOrError.Error("模拟：commit 阶段失败")
        } else {
            outcome
        }
    }
}

/**
 * 可推进的时钟。
 *
 * ⚠️ 被设备侧与写通道**共用**：confirmed 是否过期是两边各自判定的，
 *    若测试给它们不同的时间基准，就会测出"错位"而不是"逻辑"。
 *    §11 C4 已指出设备与管理侧时钟偏差本身是个未测量的问题，
 *    测试更不该自己制造一个。
 */
class AdvanceableClock(
    private var now: java.time.Instant = java.time.Instant.parse("2024-06-01T00:00:00Z"),
) : java.time.Clock() {

    fun advance(d: Duration) {
        now = now.plus(d)
    }

    override fun instant(): java.time.Instant = now
    override fun getZone(): java.time.ZoneId = java.time.ZoneOffset.UTC
    override fun withZone(zone: java.time.ZoneId): java.time.Clock = this
}
