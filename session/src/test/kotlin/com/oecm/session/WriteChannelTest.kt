/*
 * OECM — session (test)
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
package com.oecm.session

import com.oecm.plugin.Reply
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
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

    private fun createRequest(device: com.oecm.southbound.model.DeviceRef) =
        WriteRequest(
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
    private fun deleteRequest(device: com.oecm.southbound.model.DeviceRef) =
        WriteRequest(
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
        val inner =
            Regex("<confirmed(?:/>|>(.*?)</confirmed>)", RegexOption.DOT_MATCHES_ALL)
                .find(rpc.xml)
        assertNotNull(inner, "报文里必须能找到 confirmed 元素")
        assertNull(inner!!.groupValues[1].ifEmpty { null }, "confirmed 元素不得含文本内容")
        assertTrue(rpc.xml.contains("<confirm-timeout>60</confirm-timeout>"), "必须带 confirm-timeout")
    }

    @Test
    @DisplayName("§4.6-3 端到端：整条写路径下发到假设备的报文形态正确（设备侧未报形态错）")
    fun writePathSendsCorrectConfirmedShape() =
        runBlocking {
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
    fun editConfigAlwaysTargetsCandidate() =
        runBlocking {
            val (fake, arbiter, channel) = fixture()
            channel.write(createRequest(fake.device))

            val editXml = fake.received.single { it.label == "edit-config-candidate" }.xml
            assertTrue(editXml.contains("<target><candidate/></target>"), "target 必须是 candidate")
            assertFalse(editXml.contains("<target><running/>"), "禁止直接写 running（§9.5）")
            // ⚠️ t18 更正：旧断言写的是"未确认前 running 不得变化"，那是**错误假设**——
            //    真机 R2 实测 `commit confirmed` **立即生效**，断会话也不会回滚。
            //    这条用例真正要抓的仍是"edit 的 target 是 candidate"（上面两条断言），
            //    下面改成"内容确实生效在 running、candidate 已清空"（与真机一致）。
            assertEquals(1, fake.running.size, "confirmed-commit 后值已生效（R2 实测：不是等确认才生效）")
            assertEquals(0, fake.candidate.size, "commit 之后 candidate 应清空")
            arbiter.close()
        }

    @Test
    @DisplayName("§9.5 调用方送来的报文若含 <target><running/> 必须被拒（前置校验）")
    fun payloadCannotSmuggleRunningTarget() =
        runBlocking {
            val (fake, arbiter, channel) = fixture()
            val sneaky =
                createRequest(fake.device).copy(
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
    @DisplayName("§9.5 CREATE：confirmed-commit 立即生效（R2 实测）；确认只是关掉回滚窗口")
    fun createAppliesImmediatelyAndConfirmClosesWindow() =
        runBlocking {
            // ⚠️ t18 更正：这条用例原来断言"确认前 running 不变"——真机 R2 实测证伪：
            //    `commit confirmed` 之后值**就已经生效**，断会话也不会回滚（≈隐式确认）。
            //    它现在抓的是：①写路径报 PENDING_CONFIRMED（回滚窗口开着）；
            //    ②值已经落地（读回校验因此能通过）；③确认后窗口关闭、pending 清空。
            val (fake, arbiter, channel) = fixture()
            val r = channel.write(createRequest(fake.device))
            assertEquals(WriteResult.Outcome.PENDING_CONFIRMED, r.outcome)
            assertEquals(1, fake.running.size, "confirmed-commit 后值已生效（R2 实测）")
            assertTrue(fake.candidate.isEmpty(), "commit 之后 candidate 应清空")

            assertTrue(channel.confirm(fake.device, subject), "确认应成功")
            assertEquals(1, fake.running.size, "确认不应改变数据（它只是关掉回滚窗口）")
            assertFalse(channel.hasPending(fake.device), "确认后 pending 应清空")
            assertFalse(fake.hasLivePending(), "确认后设备侧窗口也应关闭")
            arbiter.close()
        }

    // ========================================================================
    // §4.6-2 pending confirmed 存活期内禁 delete
    // ========================================================================

    @Test
    @DisplayName("§4.6-2 pending 存活期内 DELETE 必须被【客户端】拒绝，设备侧零 in-use 错误")
    fun deleteIsRejectedClientSideWhilePending() =
        runBlocking {
            val (fake, arbiter, channel) = fixture()
            // 先造一个 pending confirmed
            val created = channel.write(createRequest(fake.device))
            assertEquals(WriteResult.Outcome.PENDING_CONFIRMED, created.outcome)
            assertTrue(fake.hasLivePending(), "设备侧应处于 pending 状态")

            val before = fake.received.size
            val runningBefore = fake.running.toSet()
            val r = channel.write(deleteRequest(fake.device))

            // ⚠️ 核心断言：设备侧【一次】in-use 都没被触发
            assertEquals(
                0,
                fake.inUseRejections.get(),
                "正确实现必须在客户端就拒绝，不得把 delete 发出去让设备报 in-use（§4.6-2）",
            )
            assertEquals(WriteResult.Outcome.FAILED, r.outcome)
            // ⚠️ t18：commit 之后 candidate 本来就是空的（值已生效），
            //    这条要抓的是"被拒的 delete 没有动过设备数据"，故改看 running。
            assertEquals(
                runningBefore,
                fake.running.toSet(),
                "被拒的 delete 不得改动设备数据（running 必须一字不差）：${fake.running}",
            )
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
    fun deleteWorksAfterConfirm() =
        runBlocking {
            val (fake, arbiter, channel) = fixture()
            channel.write(createRequest(fake.device))
            assertTrue(channel.confirm(fake.device, subject))
            fake.running.add("cross-1-1-1-2") // 设备侧确有一条可删的节点（与 deletePaths 一致）

            val r = channel.write(deleteRequest(fake.device))
            assertEquals(WriteResult.Outcome.CONFIRMED, r.outcome)
            assertEquals(0, fake.inUseRejections.get(), "确认后 delete 不得被拒")
            assertFalse(fake.running.contains("cross-1-1-1-2"), "delete 应生效（节点必须真的从 running 消失）")
            arbiter.close()
        }

    @Test
    @DisplayName("§4.6-2 pending 期间 RECONFIGURE 同样受限（与 DELETE 同类）")
    fun reconfigureIsRejectedWhilePending() =
        runBlocking {
            val (fake, arbiter, channel) = fixture()
            channel.write(createRequest(fake.device))

            val r =
                channel.write(
                    deleteRequest(fake.device).copy(action = "cross.reconfigure", kind = WriteKind.RECONFIGURE),
                )
            assertEquals(WriteResult.Outcome.FAILED, r.outcome)
            assertEquals(0, fake.inUseRejections.get())
            arbiter.close()
        }

    @Test
    @DisplayName("§4.6-2 pending 期间 CREATE 仍允许（这正是'confirmed + 短超时自清理'的用法）")
    fun createIsStillAllowedWhilePending() =
        runBlocking {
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
    fun timeoutAutoRollsBackWithoutExtraRpcs() =
        runBlocking {
            val (fake, arbiter, channel, _, clock) = fixtureWithClock(confirmedTimeout = Duration.ofSeconds(1))
            channel.write(createRequest(fake.device))
            // ⚠️ t18：confirmed-commit 立即生效 ⇒ 值先在 running 里；超时回滚才把它撤掉
            assertEquals(1, fake.running.size, "confirmed-commit 后值已生效（R2 实测）")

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
    fun afterTimeoutDeleteIsPossibleAgain() =
        runBlocking {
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
    fun confirmExpiredPendingIsReportedNotSent() =
        runBlocking {
            val (fake, arbiter, _, _, clock) = fixtureWithClock(confirmedTimeout = Duration.ofSeconds(1))
            val audit = InMemoryWriteAuditSink()
            val ch =
                WriteChannel(
                    arbiter,
                    audit,
                    clock = clock,
                    config = SessionConfig(confirmedTimeout = Duration.ofSeconds(1)),
                )
            ch.write(createRequest(fake.device))
            clock.advance(Duration.ofSeconds(2)) // 本地与设备侧同时过期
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
    fun failedCommitTriggersRollback() =
        runBlocking {
            val failing = DeviceCommittingWithError(dev("OXC-FAIL"))
            val host = FakeDeviceHost(mapOf(failing.device to failing))
            val arbiter = SessionArbiter(host.factory, SessionConfig.DEFAULT)
            val audit = InMemoryWriteAuditSink()
            val channel = WriteChannel(arbiter, audit)

            val r =
                channel.write(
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
    fun everyWriteProducesAuditWithWho() =
        runBlocking {
            val fake = fakeDevice("OXC-A")
            val host = FakeDeviceHost(mapOf(fake.device to fake))
            val arbiter = SessionArbiter(host.factory, SessionConfig.DEFAULT)
            val audit = InMemoryWriteAuditSink()
            val channel = WriteChannel(arbiter, audit)

            val r =
                channel.write(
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
    fun rejectedWriteIsAlsoAudited() =
        runBlocking {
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
    fun auditRecordsAlwaysCarryAllThreeWhoParts() =
        runBlocking {
            val (fake, arbiter, channel, audit, clock) =
                fixtureWithClock(confirmedTimeout = Duration.ofSeconds(60))

            // 制造四种路径：成功创建、被拒删除、确认、超时过期
            channel.write(createRequest(fake.device)) // → pending_confirmed
            channel.write(deleteRequest(fake.device)) // → 在客户端被拒（pending 存活）
            channel.confirm(fake.device, subject) // → 确认
            channel.write(createRequest(fake.device)) // 再造一个 pending
            clock.advance(Duration.ofSeconds(120)) // 让它超时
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
                action = "x",
                result = "ok",
                subject = subject,
                sessionId = "",
                messageIds = listOf(1L),
                at = java.time.Instant.now(),
                device = fakeDevice("D").device,
            )
            throw AssertionError("空 sessionId 应当被拒绝（§9.1 要求 who 含会话 id）")
        } catch (e: IllegalArgumentException) {
            // 期望
        }
        try {
            WriteAuditRecord(
                action = "x",
                result = "ok",
                subject = subject,
                sessionId = "s",
                messageIds = emptyList(),
                at = java.time.Instant.now(),
                device = fakeDevice("D").device,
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
    fun managedSessionRejectsWriteRpc() =
        runBlocking {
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
                com.oecm.plugin.Rpc(
                    xml = "<rpc><get-config><source><running/></source></get-config></rpc>",
                    label = "read",
                ),
            )

            val writeForms =
                listOf(
                    "<rpc><edit-config><target><candidate/></target></edit-config></rpc>",
                    "<rpc><commit/></rpc>",
                    "<rpc><discard-changes/></rpc>",
                    "<rpc><edit-config xmlns:nc=\"x\"><config nc:operation=\"delete\"/></edit-config></rpc>",
                )
            writeForms.forEach { xml ->
                try {
                    lease.rpc(com.oecm.plugin.Rpc(xml = xml, label = "sneaky"))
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
            "<edit-config",
            "<commit",
            "<cancel-commit",
            "<discard-changes",
            "<copy-config",
            "<delete-config",
            "<lock",
            "<unlock",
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
    fun writesGoThroughArbiterAndAreSerialized() =
        runBlocking {
            val fake = fakeDevice("OXC-A")
            val host = FakeDeviceHost(mapOf(fake.device to fake), latencyMillis = 10)
            val arbiter = SessionArbiter(host.factory, SessionConfig.DEFAULT)
            val channel = WriteChannel(arbiter, InMemoryWriteAuditSink())

            coroutineScope {
                (1..6)
                    .map { i ->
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
    fun onlyCreateUsesConfirmedCommit() =
        runBlocking {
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

    // ========================================================================
    // ★★ t18：写路径的「同会话」铁律 + 读回校验（真机 R2 实测 + mock 复现）
    //
    // 设备 fact：candidate 是**会话级**的。会话 A 里 edit、会话 B 里 commit ⇒
    // 两条 RPC 都回 <ok/>，但 running 一点没变（静默不生效）。
    // 故"edit 与 commit 落在不同会话"必须是**失败**，而不是成功。
    // ========================================================================

    /**
     * 会「踢会话」的脚本化设备：第一条 RPC 之后把会话标记为已关闭
     * ⇒ 仲裁器下一次调用必然重建会话 ⇒ edit 与 commit 落在两条会话上。
     *
     * ⚠️ 它同时**如实模拟真机语义**：candidate 按会话保存、commit 只提升本会话的候选。
     *    于是"跨会话"这条路的设备侧结果就是"什么也没落地"——这正是要抓的那个静默失效。
     */
    private class SessionKickingDevice(
        private val dev: com.oecm.southbound.model.DeviceRef,
    ) {
        /** 落地的节点（设备侧 running）：只在**同一会话** edit→commit 时才会变。 */
        val applied: MutableMap<String, String> = java.util.concurrent.ConcurrentHashMap()
        private val candidateBySession = java.util.concurrent.ConcurrentHashMap<String, String>()
        val sessionIds = java.util.concurrent.CopyOnWriteArrayList<String>()
        val rpcLabels = java.util.concurrent.CopyOnWriteArrayList<String>()
        private val opens =
            java.util.concurrent.atomic
                .AtomicInteger(0)

        fun factory(): SessionFactory = SessionFactory { open(it) }

        private fun open(device: com.oecm.southbound.model.DeviceRef): NetconfSession {
            val id = "sess-" + opens.incrementAndGet()
            sessionIds += id
            return object : NetconfSession {
                override val device: com.oecm.southbound.model.DeviceRef = device
                override val sessionId: String = id
                override val openedAt: java.time.Instant = java.time.Instant.now()

                @Volatile override var lastUsedAt: java.time.Instant = openedAt

                @Volatile override var isOpen: Boolean = true

                override suspend fun rpc(request: com.oecm.plugin.Rpc): Reply {
                    rpcLabels += request.label
                    val xml = request.xml
                    val reply =
                        when {
                            xml.contains("<get-config") -> {
                                // 读回：只返回**已落地**的内容（跨会话的候选在这里看不到）
                                val body = applied.entries.joinToString("") { "<top>${it.value}</top>" }
                                Reply("<rpc-reply><data>$body</data></rpc-reply>", 1)
                            }

                            xml.contains("<edit-config") -> {
                                val payload =
                                    Regex("<config>(.*)</config>", RegexOption.DOT_MATCHES_ALL)
                                        .find(xml)
                                        ?.groupValues
                                        ?.get(1) ?: ""
                                candidateBySession[sessionId] = payload
                                Reply("<rpc-reply><ok/></rpc-reply>", 1)
                            }

                            xml.contains("<commit") -> {
                                // ★ 真机语义：只提升**本会话**的候选；跨会话时什么也不发生，但仍回 ok
                                candidateBySession.remove(sessionId)?.let { applied["cross"] = it }
                                Reply("<rpc-reply><ok/></rpc-reply>", 1)
                            }

                            else -> Reply("<rpc-reply><ok/></rpc-reply>", 1)
                        }
                    // ★ 设备踢掉会话（空闲回收/设备侧踢人）：下一条 RPC 必然落在新会话上
                    isOpen = false
                    return reply
                }

                override fun close() {
                    isOpen = false
                }
            }
        }
    }

    private fun crossCreate(device: com.oecm.southbound.model.DeviceRef) =
        WriteRequest(
            device = device,
            action = "cross.add",
            kind = WriteKind.CREATE,
            payload = "<cross><src-port>PORT-1-1-1</src-port><dst-port>PORT-1-1-2</dst-port></cross>",
            subject = subject,
        )

    @Test
    @DisplayName("★★ [t18] 设备回 ok 但读回不一致 ⇒ write_not_landed，审计带读回原文（不再以 ok 为成功判据）")
    fun readBackMismatchIsNotLanded() =
        runBlocking {
            // 夹具：edit/commit 都回 ok，但 get-config **读不到值**（= 跨会话静默失效的真机症状）
            val fake = DeviceLosingWrites(dev("OXC-LOST"))
            val host = FakeDeviceHost(mapOf(fake.device to fake))
            val arbiter = SessionArbiter(host.factory, SessionConfig.DEFAULT)
            val audit = InMemoryWriteAuditSink()
            val channel = WriteChannel(arbiter, audit)

            val r = channel.write(createRequest(fake.device))

            assertEquals(
                WriteResult.Outcome.FAILED,
                r.outcome,
                "设备回 ok 但读回不一致 ⇒ 必须失败（旧的'以 ok 为判据'会把这里记成成功）",
            )
            val rec = audit.last()!!
            assertEquals("write_not_landed", rec.detail["error_code"], "失败类别必须是 write_not_landed：${rec.detail}")
            assertTrue(
                rec.detail["readback"]?.contains("<data") == true,
                "审计要留下读回原文（截断），否则排查时只能猜设备回了什么：${rec.detail}",
            )
            assertTrue(rec.result.contains("failed"), "审计结果必须是失败：${rec.result}")
            arbiter.close()
        }

    @Test
    @DisplayName("★★ [t18] 正常 CREATE/DELETE：读回一致才报成功（read-back 是真的在跑）")
    fun readBackConfirmsBothCreateAndDelete() =
        runBlocking {
            val (fake, arbiter, channel) = fixture()

            val created = channel.write(createRequest(fake.device))
            assertEquals(WriteResult.Outcome.PENDING_CONFIRMED, created.outcome)
            // 读回真的发生过：一次 get-config（备份之外）
            // ⚠️ 读回复用的是生产侧的 NetconfXml.getConfig（label = get-config-backup）：
            //    备份与读回是同一形态的报文，不另造一条。
            assertTrue(
                fake.received.count { it.label == "get-config-backup" } >= 1,
                "CREATE 之后必须读回：${fake.received.map { it.label }}",
            )
            // 读回内容与意图一致（假设备把 payload 存进 runningXml，get-config 回的是值）
            assertEquals(1, fake.running.size)

            assertTrue(channel.confirm(fake.device, subject))
            fake.running.add("cross-1-1-1-2")
            val deleted = channel.write(deleteRequest(fake.device))
            assertEquals(WriteResult.Outcome.CONFIRMED, deleted.outcome, "DELETE 读回为空 ⇒ 落地，报成功")
            assertFalse(fake.running.contains("cross-1-1-1-2"))
            arbiter.close()
        }

    @Test
    @DisplayName("★★ [t18] deferred confirm：确认时会话已丢 ⇒ 不盲发确认，读回已落地 ⇒ confirm_skipped_session_lost")
    fun deferredConfirmWithLostSessionVerifiesInsteadOfBlindConfirm() =
        runBlocking {
            val f = fixtureWithClock()
            val (fake, arbiter, channel) = Triple(f.fake, f.arbiter, f.channel)
            val audit = f.audit
            assertEquals(WriteResult.Outcome.PENDING_CONFIRMED, channel.write(createRequest(fake.device)).outcome)
            val commitsBefore = fake.plainCommits.get()

            // 会话被回收（真机：空闲回收/设备踢人；R2 实测断会话**不会**回滚）
            arbiter.closeDevice(fake.device)
            assertNull(arbiter.currentSessionId(fake.device), "夹具前提：会话已关闭")

            val outcome = channel.confirmDetailed(fake.device, subject)

            assertEquals(
                ConfirmOutcome.SKIPPED_SESSION_LOST,
                outcome,
                "会话对不上时不得盲发确认；读回已落地 ⇒ 明确报'跳过确认（会话已丢）'：audit=${audit.last()}",
            )
            assertEquals(
                commitsBefore,
                fake.plainCommits.get(),
                "★ 绝不能把确认发到另一条会话上（那是语义完全不对的报文）",
            )
            assertFalse(channel.hasPending(fake.device), "会话丢了之后 pending 不该继续挂着")
            val rec = audit.last()!!
            assertEquals("confirm_skipped_session_lost", rec.result, rec.toString())
            assertTrue(
                rec.detail["note"]!!.contains("断会话不会自动回滚"),
                "审计必须写明'断会话不会自动回滚'（否则有人会以为没确认=没生效）：${rec.detail}",
            )
            assertTrue(rec.detail["actual_session"]!!.contains("已关闭"), rec.detail.toString())
            arbiter.close()
        }

    @Test
    @DisplayName("★★ [t18] deferred confirm：会话已丢且读回没落地 ⇒ NOT_LANDED（不是'已确认'）")
    fun deferredConfirmWithLostSessionAndNoDataIsNotLanded() =
        runBlocking {
            // 夹具：commit 之后设备把值丢掉（模拟"设备侧值消失"）
            val fake = DeviceLosingAfterCommit(dev("OXC-LOST3"))
            val host = FakeDeviceHost(mapOf(fake.device to fake))
            val arbiter = SessionArbiter(host.factory, SessionConfig.DEFAULT)
            val audit = InMemoryWriteAuditSink()
            val channel = WriteChannel(arbiter, audit)

            // ⚠️ 写路径自己的读回**通过**了（值当时在），之后设备把值丢掉 ⇒ pending 已记下
            assertEquals(WriteResult.Outcome.PENDING_CONFIRMED, channel.write(createRequest(fake.device)).outcome)

            arbiter.closeDevice(fake.device)
            val outcome = channel.confirmDetailed(fake.device, subject)

            assertEquals(
                ConfirmOutcome.NOT_LANDED,
                outcome,
                "会话已丢且读回看不到值 ⇒ 必须报 NOT_LANDED（不能报 CONFIRMED）",
            )
            assertEquals("write_not_landed", audit.last()!!.result, audit.last().toString())
            assertTrue(
                audit.last()!!.detail["note"]!!.contains("没有落地"),
                "审计要说清'读回证明没落地'：${audit.last()!!.detail}",
            )
            arbiter.close()
        }

    @Test
    @DisplayName("★★ [t18 先红] edit 之后会话被设备踢掉 ⇒ 必须中止并报失败（真机会回 ok 但静默不生效）")
    fun crossSessionEditAndCommitMustFail() =
        runBlocking {
            // ⚠️ 这条用例在 t18 **改动之前**是红的：旧实现把 edit 与 commit 拆成两次
            //    `arbiter.rpc`，中途会话被换掉时两次都成功 ⇒ 结果 PENDING_CONFIRMED、审计写成功，
            //    而设备侧什么都没落地（candidate 是会话级的）。改前实测输出：
            //      "跨会话的写必须报失败，而不是成功：outcome=PENDING_CONFIRMED（设备侧什么都没落地）"
            //    改后它抓的是：①**中止**（commit 一条都不发，绝不在新会话上重试）；
            //                 ②结果与审计都是失败；③设备侧确实什么也没落地。
            val dev =
                com.oecm.southbound.model
                    .DeviceRef("OXC-X")
            val scripted = SessionKickingDevice(dev)
            val arbiter = SessionArbiter(scripted.factory(), SessionConfig.DEFAULT)
            val audit = InMemoryWriteAuditSink()
            val channel = WriteChannel(arbiter, audit)

            val result = channel.write(crossCreate(dev))

            // ★ 设备侧事实：edit 到了、commit **没发**（序列在会话关闭处中止，不重试）
            assertTrue(
                scripted.rpcLabels.contains("edit-config-candidate"),
                "夹具前提：edit 必须真的发出去过，实际=${scripted.rpcLabels}",
            )
            assertFalse(
                scripted.rpcLabels.any { it == "commit-confirmed" || it == "commit" },
                "会话中途没了 ⇒ **不得**再发 commit（发到新会话上就是静默失效的根源）：${scripted.rpcLabels}",
            )
            assertTrue(
                scripted.applied.isEmpty(),
                "设备侧事实：跨会话时什么也不会落地（真机语义），实际=${scripted.applied}",
            )
            // ★ 我们要的结论
            assertTrue(
                result.outcome != WriteResult.Outcome.CONFIRMED &&
                    result.outcome != WriteResult.Outcome.PENDING_CONFIRMED,
                "跨会话的写必须报失败，而不是成功：outcome=${result.outcome}（设备侧什么都没落地）",
            )
            assertEquals(
                "session_changed",
                audit.last()!!.detail["error_code"],
                "审计必须说清失败类别（session_changed）：${audit.last()!!.detail}",
            )
            assertTrue(
                audit.last()!!.result.contains("failed") || audit.last()!!.result.contains("not_landed"),
                "审计也必须记失败（不能写成功）：${audit.last()}",
            )
            arbiter.close()
        }
}

/**
 * edit/commit 都回 ok，但 **get-config 读不到任何值**（模拟"跨会话静默失效"的真机症状）。
 *
 * ⚠️ 这是 t18 的核心对照：旧实现把这种写记成成功，新实现必须记 `write_not_landed`。
 */
private class DeviceLosingWrites(
    device: com.oecm.southbound.model.DeviceRef,
) : FakeNetconfDevice(device) {
    override fun handle(rpc: com.oecm.plugin.Rpc): FakeNetconfDevice.ReplyOrError {
        val outcome = super.handle(rpc)
        return if (rpc.xml.contains("<get-config")) {
            // 设备回"成功"，但内容为空（= 值没落地）
            FakeNetconfDevice.ReplyOrError.Ok(
                com.oecm.plugin.Reply("<rpc-reply><data/></rpc-reply>", 1),
            )
        } else {
            outcome
        }
    }
}

/**
 * 写路径自己的读回**通过**（值当时在），之后设备侧把值丢掉
 * （模拟"写报了成功、随后值消失"）⇒ 用于"会话已丢 + 读回没落地"那条。
 *
 * ⚠️ 用"从第 2 次 get-config 起返回空"来模拟：本用例的请求没给 backupPaths，
 *    故第 1 次 get-config 就是写路径自己的读回（通过），第 2 次是确认阶段的读回（空）。
 *    时序与真机一致，不靠 sleep。
 */
private class DeviceLosingAfterCommit(
    device: com.oecm.southbound.model.DeviceRef,
) : FakeNetconfDevice(device) {
    private val getConfigs =
        java.util.concurrent.atomic
            .AtomicInteger(0)

    override fun handle(rpc: com.oecm.plugin.Rpc): FakeNetconfDevice.ReplyOrError {
        val outcome = super.handle(rpc)
        return if (rpc.xml.contains("<get-config") && getConfigs.incrementAndGet() >= 2) {
            FakeNetconfDevice.ReplyOrError.Ok(com.oecm.plugin.Reply("<rpc-reply><data/></rpc-reply>", 1))
        } else {
            outcome
        }
    }
}

/** 在 commit 阶段返回错误的假设备，用于验证失败回滚路径。 */
private class DeviceCommittingWithError(
    device: com.oecm.southbound.model.DeviceRef,
) : FakeNetconfDevice(device) {
    override fun handle(rpc: com.oecm.plugin.Rpc): FakeNetconfDevice.ReplyOrError {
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

/**
 * 写路径的**并发与取消**（2026-11-02 审计发现的两条）。
 *
 * 单独成一个类，理由：这两条验的是 WriteChannel 的**状态机原子性**，
 * 与 WriteChannelTest 的"报文形态/权限/回滚"是两回事；夹具也只用到公开构造。
 */
class WriteChannelConcurrencyTest {
    private val subject = WriteSubject.Plugin("cross-plugin", "conc-42")

    private fun fixtureHost(latencyMillis: Long): Triple<FakeNetconfDevice, SessionArbiter, WriteChannel> {
        val clock = java.time.Clock.systemUTC()
        val fake =
            FakeNetconfDevice(
                com.oecm.southbound.model
                    .DeviceRef("OXC-CONC"),
                clock = clock,
            )
        val host = FakeDeviceHost(mapOf(fake.device to fake), latencyMillis)
        val config = SessionConfig()
        val arbiter = SessionArbiter(host.factory, config, clock = clock)
        val channel = WriteChannel(arbiter, InMemoryWriteAuditSink(), clock = clock, config = config)
        return Triple(fake, arbiter, channel)
    }

    private fun request(device: com.oecm.southbound.model.DeviceRef) =
        WriteRequest(
            device = device,
            action = "cross.add",
            kind = WriteKind.CREATE,
            payload = "<cross><src-port>PORT-1-1-1</src-port><dst-port>PORT-1-1-2</dst-port></cross>",
            subject = subject,
        )

    @Test
    @DisplayName("★★ 同一设备的两次写不得在设备侧交错（RPC 序列必须成对）")
    fun concurrentWritesOnSameDeviceDoNotInterleave() =
        runBlocking {
            val (fake, arbiter, channel) = fixtureHost(latencyMillis = 80)
            // 两次写并发提交。
            val jobs =
                (1..2).map {
                    async(Dispatchers.IO) { channel.write(request(fake.device)) }
                }
            jobs.awaitAll()

            // ★ 判据放在**设备侧收到的报文顺序**上，而不是"有几个协程在 write 里"
            //   （后者必然为 2：没拿到锁的那个也在函数里等着，量它等于没量）。
            //   串行 ⇒ 每组写自己成块：[edit, commit] [edit, commit]
            //   交错 ⇒ [edit, edit, commit, commit] —— 这正是修复前会出现的形态。
            val labels = fake.received.map { it.label }
            assertEquals(6, labels.size, "两次 CREATE 各 3 条 RPC（edit / commit / 读回备份）：" + labels)
            val first = labels.take(3)
            val second = labels.drop(3)
            assertEquals(first, second, "两次写的 RPC 必须各自成块，不得交错：" + labels)
            assertEquals("edit-config-candidate", first.first(), "每块的第一条应当是 edit（实际：" + labels + "）")
            arbiter.close()
        }

    @Test
    @DisplayName("★★ 取消之后不得继续发回滚 RPC（取消不是写失败）")
    fun cancellationDoesNotTriggerRollback() =
        runBlocking {
            val (fake, arbiter, channel) = fixtureHost(latencyMillis = 3_000)
            val job =
                launch(Dispatchers.IO) {
                    runCatching { channel.write(request(fake.device)) }
                }
            val deadline = System.currentTimeMillis() + 5_000
            while (fake.received.isEmpty() && System.currentTimeMillis() < deadline) {
                kotlinx.coroutines.delay(20)
            }
            assertTrue(fake.received.isNotEmpty(), "写必须已经开始（否则本用例测不到取消点）")
            val beforeCancel = fake.received.size
            job.cancel()
            job.join()
            // 修复前的实现会在这里继续走 rollback（发 delete/edit 报文）。
            kotlinx.coroutines.delay(500)
            assertEquals(
                beforeCancel,
                fake.received.size,
                "取消之后仍在发报文（说明把取消当成写失败去回滚了）：取消前=" + beforeCancel +
                    "，取消后=" + fake.received.size +
                    "，新增=" + fake.received.drop(beforeCancel).map { it.label },
            )
            arbiter.close()
        }
}

/**
 * confirmed 超时清理必须与写/确认**共用同一把设备锁**（2026-11-03 审计）。
 *
 * 行为测试，不暴露内部状态：用**闩锁**把确认流程精确卡在 RPC 里
 * （那一刻它必然持有设备锁），再用"已过期"的时间调用清理，
 * 断言清理**跳过**该设备、并且**没有**记超时审计。
 *
 * ⚠️ 用闩锁而不是 latency：latency 只说明"可能慢"，确认完全可能在断言之前就收尾
 *    （我第一版就是这么写的，反例下照样绿 —— 等于没测到）。
 */
class WritePathExpireWhileConfirmingTest {
    private val subject = WriteSubject.Plugin("cross-plugin", "exp-2")

    private class MutableClock(
        var now: java.time.Instant,
    ) : java.time.Clock() {
        override fun instant(): java.time.Instant = now

        override fun getZone(): java.time.ZoneId = java.time.ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId): java.time.Clock = this
    }

    /**
     * 会把 **commit 报文**卡住的假设备：进入 handle 时放行 [entered]，
     * 然后等 [release]，再交给父类处理。
     */
    private class BlockingCommitDevice(
        device: com.oecm.southbound.model.DeviceRef,
        clock: java.time.Clock,
        private val entered: java.util.concurrent.CountDownLatch,
        private val release: java.util.concurrent.CountDownLatch,
    ) : FakeNetconfDevice(device, clock = clock) {
        /**
         * ⚠️ 只在 [armed] 之后才卡 commit：写入阶段自己也会发 commit-confirmed，
         *    不加这个开关就会把**写**卡住，等到测试去等确认时锁已经空了
         *    —— 那会让用例在"没锁"的情况下也绿（我第一版就是这样）。
         */
        @Volatile
        var armed: Boolean = false

        override fun handle(rpc: com.oecm.plugin.Rpc): FakeNetconfDevice.ReplyOrError {
            if (armed && rpc.label.startsWith("commit")) {
                entered.countDown()
                release.await(30, java.util.concurrent.TimeUnit.SECONDS)
            }
            return super.handle(rpc)
        }
    }

    private fun request(device: com.oecm.southbound.model.DeviceRef) =
        WriteRequest(
            device = device,
            action = "cross.add",
            kind = WriteKind.CREATE,
            payload = "<cross><src-port>PORT-1-1-1</src-port><dst-port>PORT-1-1-2</dst-port></cross>",
            subject = subject,
        )

    @Test
    @DisplayName("★★ 确认流程持有设备锁时，超时清理必须跳过（不清 pending、不记超时审计）")
    fun expirePendingSkipsWhileConfirmHoldsLock() =
        runBlocking {
            val clock = MutableClock(java.time.Instant.parse("2026-11-03T00:00:00Z"))
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val fake =
                BlockingCommitDevice(
                    com.oecm.southbound.model
                        .DeviceRef("OXC-EXP2"),
                    clock,
                    entered,
                    release,
                )
            val host = FakeDeviceHost(mapOf(fake.device to fake))
            val config = SessionConfig()
            val arbiter = SessionArbiter(host.factory, config, clock = clock)
            val audit = InMemoryWriteAuditSink()
            val channel = WriteChannel(arbiter, audit, clock = clock, config = config)

            // ① 造一条 pending（未过期）
            val first = channel.write(request(fake.device))
            assertEquals(WriteResult.Outcome.PENDING_CONFIRMED, first.outcome, "前置：需要一条 pending")
            val beforeAudit = audit.snapshot().size

            // ② 写入已经结束 ⇒ 现在才"装上卡子"，只卡**确认**的那一次 commit
            fake.armed = true

            // 起确认；它会在 commit 处卡住 ⇒ **持锁**
            val confirming =
                launch(Dispatchers.IO) {
                    runCatching { channel.confirmDetailed(fake.device, subject) }
                }
            assertTrue(
                entered.await(10, java.util.concurrent.TimeUnit.SECONDS),
                "确认流程必须真的卡在 commit 上（否则本用例测不到锁内窗口）",
            )

            // ③ 卡住的这一刻把时钟推过期，再调清理：必须跳过
            clock.now = clock.now.plusSeconds(120)
            val expired = channel.expirePending()
            assertTrue(expired.isEmpty(), "确认流程持锁时，清理必须跳过，实际清了：" + expired)
            assertNotNull(
                channel.pendingOf(fake.device),
                "pending 不得被清理删掉：确认流程正拿着它跑 commit",
            )
            val timeouts = audit.snapshot().drop(beforeAudit).filter { it.result == "timeout" }
            assertTrue(timeouts.isEmpty(), "跳过时不得写'超时'审计，实际：" + timeouts.size + " 条")

            // ④ 放行，确认流程正常收尾
            release.countDown()
            confirming.join()
            assertTrue(confirming.isCompleted, "确认流程必须能正常收尾，不被清理打断")
            arbiter.close()
        }
}
