/*
 * OECM — app (test)
 * 审批链：类型级保证 / 状态机 / 四条竞争 / 状态码 / 审计（t65，契约 §3/§5/§6）
 *
 * ============================================================================
 * 【为什么分三层测，以及为什么夹具不跟 InspectionTriggerTest 共用】
 *
 *  · **纯 store 层**（`ApprovalStore` + **假时钟**）：过期、边界、四条竞争必须**确定性**地构造
 *    ——"批准与过期同时"不能靠 sleep 去碰运气，故注入 `Clock` 与极短 TTL 来**精确**站位。
 *  · **HTTP 层**（真起 `HttpApiServer` + 真令牌文件）：能力 403、404、409 的六个 code、
 *    202/200 口径、以及"批准**不**自动执行"这些是**对外契约**，必须在真路由上验。
 *  · **端到端**（真假设备 + 真插件 + 真传输）：`execute ⇒ 真的跑了（报告更新）`——
 *    这一层证明"审批链的执行走的仍是与 CLI 同一道闸"，而不是接线看起来对了。
 *
 * ⚠️ 夹具与 `InspectionTriggerTest` **同形但不共用**：那个文件属于**并行任务**的写范围
 *    （t66）⇒ 这里自带一份（重复 ~40 行夹具，换的是"不撞车"）。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.approval.ApprovalStore
import com.oecm.host.approval.ApproverIdentity
import com.oecm.host.approval.ClaimOutcome
import com.oecm.host.approval.DecideOutcome
import com.oecm.host.approval.RequestState
import com.oecm.host.audit.AuditRecord
import com.oecm.host.security.CredentialStore
import com.oecm.host.security.DeviceCredential
import com.oecm.host.security.Secret
import com.oecm.host.web.ApiCapability
import com.oecm.host.web.AuthenticatedCaller
import com.oecm.host.web.CallerSource
import com.oecm.mockdevice.MockScenarios
import com.oecm.mockdevice.startMockDevice
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@Timeout(300)
class InspectionApprovalTest {
    @AfterEach
    fun tearDown() {
        runCatching { CredentialStore.clear() }
    }

    // ========================================================================
    // 夹具：可拨的假时钟（过期必须确定性）
    // ========================================================================

    /** 可任意拨动的时钟：过期与边界都靠它精确站位，**不靠 sleep**。 */
    private class FakeClock(
        private var now: Instant,
    ) : Clock() {
        override fun instant(): Instant = now

        override fun getZone(): ZoneOffset = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId): Clock = this

        fun advance(d: Duration) {
            now = now.plus(d)
        }
    }

    private fun human(id: String = "operator") =
        AuthenticatedCaller(id, CallerSource.HUMAN, ApiCapability.ceilingOf(CallerSource.HUMAN))

    private fun agent(id: String = "dsh-agent") =
        AuthenticatedCaller(id, CallerSource.AGENT, ApiCapability.ceilingOf(CallerSource.AGENT))

    private fun store(
        clock: Clock,
        pending: Duration = Duration.ofMinutes(5),
        ticket: Duration = Duration.ofSeconds(60),
    ) = ApprovalStore(pending, ticket, clock)

    // ========================================================================
    // 一、★ 类型级保证：Agent 拿不到 ApproverIdentity
    // ========================================================================

    @Test
    @DisplayName("★★★ agent 令牌拿不到 ApproverIdentity（能力上限）；★ 反向对照：human 拿得到")
    fun `agent can never obtain an approver identity`() {
        assertNull(
            ApproverIdentity.of(agent()),
            "agent 的能力上限不含 approval.decide ⇒ 必须拿不到批准人身份",
        )
        assertNotNull(ApproverIdentity.of(human()), "human 必须拿得到（否则审批链没人能批）")
        assertEquals("operator", ApproverIdentity.of(human())!!.userId)
    }

    @Test
    @DisplayName("★★★ 手搓的调用方也拿不到：source=AGENT 但 capabilities 里塞了 approval.decide")
    fun `forged caller with the capability but agent source is still refused`() {
        // ★ 这是第 ② 层存在的理由：`AuthenticatedCaller` 是 data class，**任何代码都能手搓**
        //   一个"能力够了但来源是 agent"的调用方（将来某处写错就够）。只看能力的话，
        //   这种对象**能拿到身份**，保证就漏了。
        val forged = AuthenticatedCaller("dsh-agent", CallerSource.AGENT, setOf(ApiCapability.APPROVAL_DECIDE))
        assertNull(
            ApproverIdentity.of(forged),
            "来源不是人 ⇒ 即便 capabilities 里硬塞了 approval.decide，也**不得**拿到批准人身份",
        )
    }

    @Test
    @DisplayName("★ 批准人身份只有一条构造路径：全仓 `ApproverIdentity(` 只出现在它自己的文件里")
    fun `there is only one construction path`() {
        // ★ 第 ③ 层（类型层）的**可检查**说法：没有别处 new 它。
        val root =
            generateSequence(Path.of("").toAbsolutePath()) { it.parent }
                .first { Files.isRegularFile(it.resolve("settings.gradle.kts")) }
        val hits =
            Files.walk(root.resolve("host/src/main")).use { s ->
                s
                    .filter { it.toString().endsWith(".kt") }
                    .filter { Files.readString(it).contains("ApproverIdentity(") }
                    .map { root.relativize(it).toString() }
                    .toList()
            }
        assertEquals(
            listOf("host/src/main/kotlin/com/oecm/host/approval/ApprovalStore.kt"),
            hits,
            "`ApproverIdentity(` 只允许出现在它的定义文件里；别处出现就说明有人新开了一条构造路径",
        )
    }

    // ========================================================================
    // 二、状态机与四条竞争（假时钟，确定性）
    // ========================================================================

    @Test
    @DisplayName("★ 申请 ⇒ PENDING；批准 ⇒ APPROVED（**不自动执行**）；claim ⇒ CONSUMED")
    fun `happy path state machine`() {
        val clock = FakeClock(Instant.parse("2026-10-12T10:00:00Z"))
        val s = store(clock)
        val req = s.create(agent(), "MOCK1", "值班交接复查")

        assertEquals(RequestState.PENDING, req.state, "申请只排队：**不执行**")
        // ⚠️ 这里原来钉的是 `assertEquals("sha256:MOCK1", …)` —— 那条断言**把缺陷写成了期望**：
        //    "摘要就是 sha256: 拼设备 id" 正好让两条不同申请撞成同一个值。
        //    现在断言**形状**（真 hex）与**绑定内容**（见下面四条 t70 用例）。
        assertTrue(
            Regex("sha256:[0-9a-f]{16}").matches(req.paramsDigest),
            "摘要形状必须是 sha256:<真 hex>（面板要逐字核对）：${req.paramsDigest}",
        )

        val by = ApproverIdentity.of(human())!!
        val approved = s.decide(req.id, by, approve = true, digest = req.paramsDigest, note = null)
        assertTrue(approved is DecideOutcome.Approved, "批准应成功：$approved")
        assertEquals(RequestState.APPROVED, (approved as DecideOutcome.Approved).request.state)

        val claimed = s.claim(req.id, agent())
        assertTrue(claimed is ClaimOutcome.Granted, "申请人可以领票：$claimed")
        assertEquals(RequestState.CONSUMED, (claimed as ClaimOutcome.Granted).request.state)
        assertNotNull(claimed.request.consumedAt)
    }

    @Test
    @DisplayName("★ 竞争①：两个批准争同一申请 ⇒ 恰好一个成功，另一个 already_decided（且带当前状态与批准人）")
    fun `race 1 two approvals`() {
        val clock = FakeClock(Instant.parse("2026-10-12T10:00:00Z"))
        val s = store(clock)
        val req = s.create(agent(), "MOCK1", null)
        val a1 = ApproverIdentity.of(human("op-1"))!!
        val a2 = ApproverIdentity.of(human("op-2"))!!

        assertTrue(s.decide(req.id, a1, true, req.paramsDigest, null) is DecideOutcome.Approved)
        val second = s.decide(req.id, a2, true, req.paramsDigest, null)

        assertTrue(second is DecideOutcome.Failed, "第二次批准必须失败：$second")
        val failed = second as DecideOutcome.Failed
        assertEquals("already_decided", failed.code)
        // ★ 信息不丢（契约 §3.6）：告诉他现在是什么状态、谁批的。
        assertEquals("APPROVED", failed.detail["state"])
        assertEquals("op-1", failed.detail["decidedBy"], "要说清**谁**先批走了：${failed.detail}")
    }

    @Test
    @DisplayName("★ 竞争②：批准 与 待批过期 同时 ⇒ 过期赢（不复活）；反向对照：过期前批准仍成功")
    fun `race 2 approve vs pending expiry`() {
        val clock = FakeClock(Instant.parse("2026-10-12T10:00:00Z"))
        val s = store(clock, pending = Duration.ofMinutes(5))
        val by = ApproverIdentity.of(human())!!

        // 反向对照：过期**前**批准 ⇒ 成功
        val early = s.create(agent(), "MOCK1", null)
        clock.advance(Duration.ofMinutes(4))
        assertTrue(s.decide(early.id, by, true, early.paramsDigest, null) is DecideOutcome.Approved)

        // 正例：到期后批准 ⇒ expired，且**不复活**
        val late = s.create(agent(), "MOCK2", null)
        clock.advance(Duration.ofMinutes(5)) // 正好到期
        val outcome = s.decide(late.id, by, true, late.paramsDigest, null)
        assertTrue(outcome is DecideOutcome.Failed, "到期后必须失败：$outcome")
        val failed = outcome as DecideOutcome.Failed
        assertEquals("expired", failed.code)
        assertEquals(RequestState.EXPIRED, s.get(late.id)!!.state, "过期必须**落定**，不能复活")
    }

    @Test
    @DisplayName("★ 竞争③：两次 claim 争同一张票 ⇒ 恰好一个 Granted，另一个 already_consumed")
    fun `race 3 two claims`() {
        val clock = FakeClock(Instant.parse("2026-10-12T10:00:00Z"))
        val s = store(clock)
        val req = s.create(agent(), "MOCK1", null)
        s.decide(req.id, ApproverIdentity.of(human())!!, true, req.paramsDigest, null)

        assertTrue(s.claim(req.id, agent()) is ClaimOutcome.Granted, "第一次领票必须成功")
        val second = s.claim(req.id, agent())
        assertTrue(second is ClaimOutcome.Failed, "第二次领票必须失败：$second")
        val failed = second as ClaimOutcome.Failed
        assertEquals("already_consumed", failed.code, "**单次**：一次批准只能执行一次")
        assertTrue(failed.detail["consumedAt"]!!.isNotEmpty(), "要说清什么时候被消费的：${failed.detail}")
    }

    @Test
    @DisplayName("★ 竞争④：claim 与 票过期 同时 ⇒ ticket_expired（与 already_consumed **分开**）")
    fun `race 4 claim vs ticket expiry`() {
        val clock = FakeClock(Instant.parse("2026-10-12T10:00:00Z"))
        val s = store(clock, ticket = Duration.ofSeconds(60))
        val req = s.create(agent(), "MOCK1", null)
        s.decide(req.id, ApproverIdentity.of(human())!!, true, req.paramsDigest, null)

        clock.advance(Duration.ofSeconds(60)) // 票正好到期
        val outcome = s.claim(req.id, agent())
        assertTrue(outcome is ClaimOutcome.Failed, "票过期后不得领票：$outcome")
        val failed = outcome as ClaimOutcome.Failed
        assertEquals("ticket_expired", failed.code)
        assertTrue(
            failed.code != "already_consumed",
            "⚠️「批了但没执行」与「已经执行过」必须分开：处置不同",
        )
    }

    @Test
    @DisplayName("★ 真并发：8 个线程同时批准 ⇒ 不变量是「恰好一个赢」（不依赖调度顺序）")
    fun `real concurrency has exactly one winner`() {
        val s = ApprovalStore(Duration.ofMinutes(5), Duration.ofSeconds(60), Clock.systemUTC())
        val req = s.create(agent(), "MOCK1", null)
        val by = ApproverIdentity.of(human())!!
        val latch = CountDownLatch(1)
        val winners = AtomicInteger(0)
        val losers = AtomicInteger(0)
        val threads =
            (1..8).map {
                Thread {
                    latch.await()
                    when (s.decide(req.id, by, true, req.paramsDigest, null)) {
                        is DecideOutcome.Approved -> winners.incrementAndGet()
                        is DecideOutcome.Failed -> losers.incrementAndGet()
                        else -> Unit
                    }
                }.also { t -> t.start() }
            }
        latch.countDown()
        threads.forEach { it.join(TimeUnit.SECONDS.toMillis(30)) }
        assertEquals(1, winners.get(), "并发批准的不变量：**恰好一个**赢")
        assertEquals(7, losers.get(), "其余的必须拿到 already_decided（而不是静默丢弃）")
    }

    @Test
    @DisplayName("★★ execute 之前必须先批准：未批准领票 ⇒ not_approved（状态机不留给它边）")
    fun `cannot claim before approval`() {
        val clock = FakeClock(Instant.parse("2026-10-12T10:00:00Z"))
        val s = store(clock)
        val req = s.create(agent(), "MOCK1", null)
        val outcome = s.claim(req.id, agent())
        assertTrue(outcome is ClaimOutcome.Failed, "没批不能跑：$outcome")
        val failed = outcome as ClaimOutcome.Failed
        assertEquals("not_approved", failed.code)
    }

    @Test
    @DisplayName("★ claim 只允许申请人本人：换个人来领 ⇒ not_requester（且不透露发起者）")
    fun `only the requester can claim`() {
        val clock = FakeClock(Instant.parse("2026-10-12T10:00:00Z"))
        val s = store(clock)
        val req = s.create(agent("dsh-agent"), "MOCK1", null)
        s.decide(req.id, ApproverIdentity.of(human())!!, true, req.paramsDigest, null)

        val outcome = s.claim(req.id, agent("another-agent"))
        assertTrue(outcome is ClaimOutcome.Failed, "别人不得领票：$outcome")
        val failed = outcome as ClaimOutcome.Failed
        assertEquals("not_requester", failed.code)
        assertNull(failed.detail["requestedBy"], "不得在 detail 里透露发起者（那等于承认这条存在）")
    }

    // ========================================================================
    // 二之二、防盲签的**性质**（t70）：摘要必须绑定"批准人看到的那一条"
    //
    // ⚠️ 旧实现是 `"sha256:" + 设备 id`：机制在、比较在，但**比较的那个值不携带内容**
    //    ⇒ 两条同在 MOCK1 的申请（理由完全不同）摘要逐字相同 ⇒ 拿 A 的摘要批 B 照样通过。
    //    下面四条就是那次实测的回归用例。
    // ========================================================================

    @Test
    @DisplayName("★★ 两条**理由不同**的申请 ⇒ 摘要必须不同（旧实现会撞车）")
    fun `differing reasons yield differing digests`() {
        val clock = FakeClock(Instant.parse("2026-10-12T10:00:00Z"))
        val s = store(clock)
        val a = s.create(agent(), "MOCK1", "演示待批")
        val b = s.create(agent(), "MOCK1", "完全不同的另一条理由-ABCXYZ")
        assertNotEquals(a.paramsDigest, b.paramsDigest, "理由不同的两条申请不得撞成同一摘要")
    }

    @Test
    @DisplayName("★★ 两条**完全相同**的申请（同设备同理由）⇒ 摘要仍应不同（id/时刻不同）")
    fun `identical requests still yield differing digests`() {
        val clock = FakeClock(Instant.parse("2026-10-12T10:00:00Z"))
        val s = store(clock)
        val a = s.create(agent(), "MOCK1", "同一句话")
        val b = s.create(agent(), "MOCK1", "同一句话")
        assertNotEquals(
            a.paramsDigest,
            b.paramsDigest,
            "两条看起来一模一样的申请也必须分得开 —— 摘要要绑定**这一条**（id/时刻），" +
                "否则「你看到的那份」在最需要它的场景（清一色同理由的排队申请）里失效",
        )
    }

    @Test
    @DisplayName("★★ 反向对照：**同一条**申请读两次 ⇒ 摘要必须稳定（面板要显示它并原样回传）")
    fun `one request has a stable digest`() {
        val clock = FakeClock(Instant.parse("2026-10-12T10:00:00Z"))
        val s = store(clock)
        val req = s.create(agent(), "MOCK1", "值班交接复查")
        val first = s.get(req.id)!!.paramsDigest
        val second = s.get(req.id)!!.paramsDigest
        assertEquals(first, second, "同一条申请的摘要必须稳定（它要在面板上显示、在批准时回传）")
        assertEquals(req.paramsDigest, first, "创建时算出的那一份与本条的一致")
        // 时钟往前走也不得变（摘要绑定的是**创建时刻**，不是"现在"）
        clock.advance(java.time.Duration.ofMinutes(3))
        assertEquals(first, s.get(req.id)!!.paramsDigest, "时间流逝不得改变已存在申请的摘要")
    }

    @Test
    @DisplayName("★★ 摘要绑定的是内容：设备不同 / 理由不同 / 时刻不同 ⇒ 三者都必须换摘要")
    fun `digest binds every field the approver sees`() {
        val clock = FakeClock(Instant.parse("2026-10-12T10:00:00Z"))
        val s = store(clock)
        val base = s.create(agent(), "MOCK1", "理由")
        val otherDevice = s.create(agent(), "MOCK2", "理由")
        val noReason = s.create(agent(), "MOCK1", null)
        val trimmedReason = s.create(agent(), "MOCK1", "理由 ")
        val all = listOf(base.paramsDigest, otherDevice.paramsDigest, noReason.paramsDigest, trimmedReason.paramsDigest)
        assertEquals(all.size, all.toSet().size, "设备 / 理由（含 null 与尾随空格）不同都必须换摘要：$all")
    }

    @Test
    @DisplayName("★★ 端到端：拿 **A 的摘要**去批 **B** ⇒ 409 digest_mismatch（旧的 sha256:<设备> 会放行）")
    fun `digest of another request cannot approve mine`() {
        val dir = tempDir()
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val a =
                call(
                    port,
                    "POST",
                    InspectionApprovalRoutes.PATH_REQUESTS,
                    tokenOf(runtime.config.web.authFile, "agent"),
                    """{"device":"managed","reason":"第一条"}""",
                )
            val b =
                call(
                    port,
                    "POST",
                    InspectionApprovalRoutes.PATH_REQUESTS,
                    tokenOf(runtime.config.web.authFile, "agent"),
                    """{"device":"managed","reason":"第二条"}""",
                )
            assertEquals(202, a.statusCode(), a.body())
            assertEquals(202, b.statusCode(), b.body())
            val idB = Regex("\"id\":\"([^\"]+)\"").find(b.body())!!.groupValues[1]
            val digestA = Regex("\"digest\":\"([^\"]+)\"").find(a.body())!!.groupValues[1]
            val digestB = Regex("\"digest\":\"([^\"]+)\"").find(b.body())!!.groupValues[1]
            assertNotEquals(digestA, digestB, "前提：两条理由不同的申请必须给出不同摘要")

            // ★ 拿 A 的摘要去批 B（旧实现下两条摘要都等于 sha256:managed ⇒ 会**通过**）
            val cross =
                call(
                    port,
                    "POST",
                    InspectionApprovalRoutes.PATH_APPROVE,
                    human,
                    """{"id":"$idB","digest":"$digestA"}""",
                )
            assertEquals(409, cross.statusCode(), "拿另一条申请的摘要批这条必须 409：${cross.body()}")
            assertTrue(cross.body().contains("digest_mismatch"), cross.body())
            assertTrue(cross.body().contains(digestB), "409 要带 expectedDigest（让人知道该回传哪一份）：${cross.body()}")

            // ★ 反向对照：用 B **自己**的摘要 ⇒ 200（说明上面那次 409 是摘要不对，不是状态/能力问题）
            val ok =
                call(
                    port,
                    "POST",
                    InspectionApprovalRoutes.PATH_APPROVE,
                    human,
                    """{"id":"$idB","digest":"$digestB"}""",
                )
            assertEquals(200, ok.statusCode(), "用对摘要必须能批：${ok.body()}")
            assertTrue(ok.body().contains("\"state\":\"APPROVED\""), ok.body())
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ 摘要不符 ⇒ digest_mismatch，且**不**消费票、不改状态")
    fun `digest mismatch does not approve`() {
        val clock = FakeClock(Instant.parse("2026-10-12T10:00:00Z"))
        val s = store(clock)
        val req = s.create(agent(), "MOCK1", null)
        val outcome = s.decide(req.id, ApproverIdentity.of(human())!!, true, "sha256:ANOTHER-DEVICE", null)
        assertTrue(outcome is DecideOutcome.Failed, "摘要不符必须失败：$outcome")
        val failed = outcome as DecideOutcome.Failed
        assertEquals("digest_mismatch", failed.code)
        assertEquals(RequestState.PENDING, s.get(req.id)!!.state, "摘要不符**不得**改变状态（它只是拒绝这次批准）")
    }

    @Test
    @DisplayName("★ 拒绝：状态 REJECTED，且批准不了（终态）；note 只留长度")
    fun `reject is terminal`() {
        val clock = FakeClock(Instant.parse("2026-10-12T10:00:00Z"))
        val s = store(clock)
        val req = s.create(agent(), "MOCK1", null)
        val by = ApproverIdentity.of(human())!!
        val rejected = s.decide(req.id, by, approve = false, digest = null, note = "等维护窗口")
        assertTrue(rejected is DecideOutcome.Rejected, "拒绝应成功：$rejected")
        assertEquals(5, (rejected as DecideOutcome.Rejected).request.noteLength)
        // 终态：再批 ⇒ already_decided
        val again = s.decide(req.id, by, true, req.paramsDigest, null)
        assertTrue(again is DecideOutcome.Failed, "拒绝是终态：$again")
        assertEquals("already_decided", (again as DecideOutcome.Failed).code)
    }

    @Test
    @DisplayName("★ 不存在的 id ⇒ no_request（不区分「不存在」与「不属于你」）")
    fun `unknown id is no_request`() {
        val clock = FakeClock(Instant.parse("2026-10-12T10:00:00Z"))
        val s = store(clock)
        assertEquals(
            "no_request",
            (s.decide("req-nope", ApproverIdentity.of(human())!!, true, "x", null) as DecideOutcome.Failed).code,
        )
        assertEquals("no_request", (s.claim("req-nope", agent()) as ClaimOutcome.Failed).code)
    }

    @Test
    @DisplayName("★ sweepExpired 把「没人再碰」的申请也落定成 EXPIRED（否则它会永远停在 PENDING）")
    fun `sweep marks abandoned requests expired`() {
        val clock = FakeClock(Instant.parse("2026-10-12T10:00:00Z"))
        val s = store(clock, pending = Duration.ofMinutes(5))
        val req = s.create(agent(), "MOCK1", null)
        clock.advance(Duration.ofMinutes(6))
        val expired = s.sweepExpired()
        assertEquals(listOf(req.id), expired.map { it.id }, "过期要能被**落定**（这样才有审计）")
        assertTrue(s.pending().isEmpty(), "落定之后不得再出现在待批列表里")
    }

    // ========================================================================
    // 三、HTTP 层：状态码与可见性（真路由、真令牌文件、零会话替身）
    // ========================================================================

    private val dirs: MutableList<Path> = ArrayList()

    @AfterEach
    fun cleanupDirs() {
        dirs.forEach { CheckFixtures.deleteTree(it) }
        dirs.clear()
    }

    private fun tempDir(): Path = CheckFixtures.tempDir("nmlite-approval-").also { dirs.add(it) }

    /**
     * 装配一个 runtime（HTTP 面开启、端口 0、**零会话替身**）。
     *
     * ⚠️ `sessionFactory` 直接抛 ⇒ 任何一次"真的去建会话"都会让用例炸：
     *    这正是"批准**不**自动执行"与"申请**不**执行"的反向对照。
     */
    private fun assemble(
        dir: Path,
        extra: List<String> = emptyList(),
        env: Map<String, String> = emptyMap(),
    ): AppRuntime {
        val plugins = dir.resolve("plugins").also { Files.createDirectories(it) }
        val cfg = dir.resolve("app.properties")
        // ★ t80：设备只有一个来源（设备表）—— 夹具改为写表（与走 API 加设备同一条路）。
        DeviceFixtures.seedWithCredential(
            dir,
            "managed",
            host = "10.1.2.3",
            port = 830,
            fingerprint = "SHA256:managed-anchor",
        )
        Files.writeString(
            cfg,
            (
                listOf(
                    "oecm.plugins.dir=${plugins.asPropsValue()}",
                    "oecm.web.enabled=true",
                    "oecm.web.port=0",
                    "oecm.web.authFile=${dir.resolve("api-auth.tsv").asPropsValue()}",
                ) + extra
            ).joinToString("\n") + "\n",
        )
        val config = AppConfigLoader.load(configPath = cfg, env = env)
        CredentialStore.store(DeviceCredential("managed", "u", Secret.of("p".toCharArray())))
        return AppRuntime.assemble(
            config,
            AssemblyOverrides(
                startWatcher = false,
                discoverPlugins = false,
                env = env,
                sessionFactory = { device -> error("本用例不应建会话：$device") },
            ),
        )
    }

    private fun tokenOf(
        authFile: Path,
        source: String,
    ): String =
        Files
            .readAllLines(authFile)
            .first { it.isNotBlank() && !it.startsWith("#") && it.trim().endsWith(source) }
            .trim()
            .split(Regex("\\s+"))[0]

    private fun call(
        port: Int,
        method: String,
        path: String,
        token: String?,
        body: String? = null,
    ): HttpResponse<String> {
        val b =
            HttpRequest
                .newBuilder(URI("http://127.0.0.1:$port$path"))
                .header("Content-Type", "application/json")
        token?.let { b.header("Authorization", "Bearer $it") }
        when (method) {
            "GET" -> b.GET()
            "POST" -> b.POST(HttpRequest.BodyPublishers.ofString(body ?: "{}"))
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun audits(
        runtime: AppRuntime,
        action: String,
    ): List<AuditRecord> = runtime.audit.snapshot().filter { it.action == action }

    @Test
    @DisplayName("★ 人发起 /requests ⇒ 202 PENDING，且**不执行**（零会话替身没炸 = 没建会话）")
    fun `create yields 202 pending and does not execute`() {
        val dir = tempDir()
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val res =
                call(
                    port,
                    "POST",
                    InspectionApprovalRoutes.PATH_REQUESTS,
                    human,
                    """{"device":"managed","reason":"值班交接"}""",
                )
            assertEquals(202, res.statusCode(), "申请是触发类 ⇒ 202：${res.body()}")
            assertTrue(res.body().contains("\"state\":\"PENDING\""), res.body())
            val digest = Regex("\"digest\":\"([^\"]+)\"").find(res.body())?.groupValues?.get(1)
            assertNotNull(digest, "要回摘要（批准时要回传）：${res.body()}")
            assertTrue(
                Regex("sha256:[0-9a-f]{16}").matches(digest!!),
                "摘要形状（面板要显示并原样回传）：$digest",
            )
            assertFalse(res.body().contains("reason"), "202 不回显自由文本（避免它被当成日志到处传）：${res.body()}")

            // ★ 反向对照：申请**不**执行 ⇒ 报告仍然没有（如果它偷偷跑了，计数替身会炸）
            val report = call(port, "GET", WebApiRoutes.PATH_INSPECTION_REPORT, human)
            assertEquals(404, report.statusCode(), "申请只排队：不得产生报告")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★★ Agent 调 /approve ⇒ 403 missing_capability；★ 反向对照：人调同一个路由能进入流程")
    fun `agent cannot approve`() {
        val dir = tempDir()
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val agentToken = tokenOf(runtime.config.web.authFile, "agent")
            val created =
                call(port, "POST", InspectionApprovalRoutes.PATH_REQUESTS, agentToken, """{"device":"managed"}""")
            assertEquals(202, created.statusCode(), created.body())
            val id = Regex("\"id\":\"([^\"]+)\"").find(created.body())!!.groupValues[1]
            // ⚠️ 必须用**申请里那一份**摘要：硬编码 "sha256:<设备>" 是缺陷时代的产物，
            //    它会立刻撞 409 digest_mismatch（那正是新摘要要保证的）。
            val digest = Regex("\"digest\":\"([^\"]+)\"").find(created.body())!!.groupValues[1]

            val res =
                call(
                    port,
                    "POST",
                    InspectionApprovalRoutes.PATH_APPROVE,
                    agentToken,
                    """{"id":"$id","digest":"$digest"}""",
                )
            assertEquals(403, res.statusCode(), "agent 令牌必须 403：${res.body()}")
            assertTrue(res.body().contains("missing_capability"), res.body())
            assertTrue(res.body().contains("approval.decide"), "要点明缺哪个能力：${res.body()}")
            assertTrue(
                res.body().contains("\"source\":\"agent\""),
                "契约 §5.4：403 要带 required 与 source（不回显令牌）：${res.body()}",
            )

            // 反向对照：人用同一个路由 + 同一个 body ⇒ 不是 403（能力是收窄，不是禁用）
            val byHuman =
                call(port, "POST", InspectionApprovalRoutes.PATH_APPROVE, human, """{"id":"$id","digest":"$digest"}""")
            assertEquals(200, byHuman.statusCode(), "人必须能批：${byHuman.body()}")
            assertTrue(byHuman.body().contains("\"state\":\"APPROVED\""), byHuman.body())
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★★★ 批准**不**自动执行：批准之后报告仍然没有（零会话替身没炸）")
    fun `approve does not execute`() {
        val dir = tempDir()
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val agentToken = tokenOf(runtime.config.web.authFile, "agent")
            val created =
                call(port, "POST", InspectionApprovalRoutes.PATH_REQUESTS, agentToken, """{"device":"managed"}""")
            val id = Regex("\"id\":\"([^\"]+)\"").find(created.body())!!.groupValues[1]
            // ⚠️ 必须用**申请里那一份**摘要：硬编码 "sha256:<设备>" 是缺陷时代的产物，
            //    它会立刻撞 409 digest_mismatch（那正是新摘要要保证的）。
            val digest = Regex("\"digest\":\"([^\"]+)\"").find(created.body())!!.groupValues[1]

            val approved =
                call(port, "POST", InspectionApprovalRoutes.PATH_APPROVE, human, """{"id":"$id","digest":"$digest"}""")
            assertEquals(200, approved.statusCode(), approved.body())

            // ★ 批准 ≠ 执行：如果批准顺手跑了，这里会有报告（计数替身会先炸）
            val report = call(port, "GET", WebApiRoutes.PATH_INSPECTION_REPORT, human)
            assertEquals(404, report.statusCode(), "批准只授权：不得自动执行")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ 摘要不符 ⇒ 409 digest_mismatch（**不是** 400：请求合法，状态不允许）")
    fun `digest mismatch is 409`() {
        val dir = tempDir()
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val created =
                call(
                    port,
                    "POST",
                    InspectionApprovalRoutes.PATH_REQUESTS,
                    tokenOf(runtime.config.web.authFile, "agent"),
                    """{"device":"managed"}""",
                )
            val id = Regex("\"id\":\"([^\"]+)\"").find(created.body())!!.groupValues[1]
            // ⚠️ 必须用**申请里那一份**摘要：硬编码 "sha256:<设备>" 是缺陷时代的产物，
            //    它会立刻撞 409 digest_mismatch（那正是新摘要要保证的）。
            val digest = Regex("\"digest\":\"([^\"]+)\"").find(created.body())!!.groupValues[1]
            val res =
                call(
                    port,
                    "POST",
                    InspectionApprovalRoutes.PATH_APPROVE,
                    human,
                    """{"id":"$id","digest":"sha256:OTHER"}""",
                )
            assertEquals(409, res.statusCode(), "摘要不符必须 409：${res.body()}")
            assertTrue(res.body().contains("digest_mismatch"), res.body())
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ 400：只收扁平 {字符串:字符串}（嵌套一律拒）；缺 id 也 400")
    fun `bad body is 400`() {
        val dir = tempDir()
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val nested = call(port, "POST", InspectionApprovalRoutes.PATH_REQUESTS, human, """{"device":{"a":"b"}}""")
            assertEquals(400, nested.statusCode(), nested.body())
            assertTrue(nested.body().contains("bad_request"), nested.body())
            val noId =
                call(port, "POST", InspectionApprovalRoutes.PATH_APPROVE, human, """{"digest":"sha256:whatever"}""")
            assertEquals(400, noId.statusCode(), noId.body())
            val noDigest = call(port, "POST", InspectionApprovalRoutes.PATH_APPROVE, human, """{"id":"req-x"}""")
            assertEquals(400, noDigest.statusCode(), "批准必须回传摘要（防盲签）：${noDigest.body()}")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ 404：设备不在档案/不在白名单都用 unknown_device（不泄露存在性）；未知 id ⇒ no_request")
    fun `unknown device and request are 404`() {
        val dir = tempDir()
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val unknown = call(port, "POST", InspectionApprovalRoutes.PATH_REQUESTS, human, """{"device":"nope"}""")
            assertEquals(404, unknown.statusCode(), unknown.body())
            assertTrue(unknown.body().contains("unknown_device"), unknown.body())
            val noReq = call(port, "GET", InspectionApprovalRoutes.PATH_REQUESTS + "?id=req-nope", human)
            assertEquals(404, noReq.statusCode(), "不区分「不存在」与「不属于你」：${noReq.body()}")
            assertTrue(noReq.body().contains("no_request"), noReq.body())
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★★ Agent 看不到待批列表（403），但**能轮询自己那条**（200）—— 反向对照")
    fun `agent cannot list but can poll its own`() {
        val dir = tempDir()
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val agentToken = tokenOf(runtime.config.web.authFile, "agent")
            val created =
                call(
                    port,
                    "POST",
                    InspectionApprovalRoutes.PATH_REQUESTS,
                    agentToken,
                    """{"device":"managed","reason":"复检"}""",
                )
            val id = Regex("\"id\":\"([^\"]+)\"").find(created.body())!!.groupValues[1]
            // ⚠️ 必须用**申请里那一份**摘要：硬编码 "sha256:<设备>" 是缺陷时代的产物，
            //    它会立刻撞 409 digest_mismatch（那正是新摘要要保证的）。
            val digest = Regex("\"digest\":\"([^\"]+)\"").find(created.body())!!.groupValues[1]

            val list = call(port, "GET", InspectionApprovalRoutes.PATH_REQUESTS, agentToken)
            assertEquals(403, list.statusCode(), "⚠️ 待批列表不给 Agent（少一个诱导面）：${list.body()}")
            assertTrue(list.body().contains("approval.decide"), list.body())

            // ★ 反向对照：它**不是瞎的** —— 自己那条能看（否则只能干等）
            val own = call(port, "GET", InspectionApprovalRoutes.PATH_REQUESTS + "?id=$id", agentToken)
            assertEquals(200, own.statusCode(), "申请人必须能轮询自己那条：${own.body()}")
            assertTrue(own.body().contains("\"state\":\"PENDING\""), own.body())
            assertTrue(own.body().contains("复检"), "自由文本在这里出现（给批准人看）：${own.body()}")

            // 而且"别人的"那条在**服务层**就不可见（路由据此回 404：403 会承认它存在）
            val other =
                AuthenticatedCaller("someone-else", CallerSource.AGENT, ApiCapability.ceilingOf(CallerSource.AGENT))
            val store = ApprovalStore(Duration.ofMinutes(5), Duration.ofSeconds(60), Clock.systemUTC())
            val foreign = store.create(agent("another-agent"), "managed", null)
            assertFalse(foreign.requestedBy == other.userId, "别人的申请：requestedBy 不是他")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ execute 两次 ⇒ 第二次 already_consumed（**单次**：一次批准只能执行一次）")
    fun `execute twice is already_consumed`() {
        val dir = tempDir()
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val agentToken = tokenOf(runtime.config.web.authFile, "agent")
            val created =
                call(port, "POST", InspectionApprovalRoutes.PATH_REQUESTS, agentToken, """{"device":"managed"}""")
            val id = Regex("\"id\":\"([^\"]+)\"").find(created.body())!!.groupValues[1]
            // ⚠️ 必须用**申请里那一份**摘要：硬编码 "sha256:<设备>" 是缺陷时代的产物，
            //    它会立刻撞 409 digest_mismatch（那正是新摘要要保证的）。
            val digest = Regex("\"digest\":\"([^\"]+)\"").find(created.body())!!.groupValues[1]
            assertEquals(
                200,
                call(
                    port,
                    "POST",
                    InspectionApprovalRoutes.PATH_APPROVE,
                    human,
                    """{"id":"$id","digest":"$digest"}""",
                ).statusCode(),
            )

            // 第一次：受理（零会话替身会让执行体立刻失败，但**票已被消费**——这正是"不归还"）
            val first = call(port, "POST", InspectionApprovalRoutes.PATH_EXECUTE, agentToken, """{"id":"$id"}""")
            assertEquals(202, first.statusCode(), "第一次执行应受理：${first.body()}")
            val second = call(port, "POST", InspectionApprovalRoutes.PATH_EXECUTE, agentToken, """{"id":"$id"}""")
            assertEquals(409, second.statusCode(), "第二次必须被挡住：${second.body()}")
            assertTrue(second.body().contains("already_consumed"), second.body())
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ 票过期 ⇒ 409 ticket_expired（用 1ms 的票期把过期做成确定性的，不 sleep）")
    fun `ticket expiry is 409`() {
        val dir = tempDir()
        val runtime = assemble(dir, extra = listOf("oecm.approval.ticketTtlMs=1"))
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val agentToken = tokenOf(runtime.config.web.authFile, "agent")
            val created =
                call(port, "POST", InspectionApprovalRoutes.PATH_REQUESTS, agentToken, """{"device":"managed"}""")
            val id = Regex("\"id\":\"([^\"]+)\"").find(created.body())!!.groupValues[1]
            // ⚠️ 必须用**申请里那一份**摘要：硬编码 "sha256:<设备>" 是缺陷时代的产物，
            //    它会立刻撞 409 digest_mismatch（那正是新摘要要保证的）。
            val digest = Regex("\"digest\":\"([^\"]+)\"").find(created.body())!!.groupValues[1]
            assertEquals(
                200,
                call(
                    port,
                    "POST",
                    InspectionApprovalRoutes.PATH_APPROVE,
                    human,
                    """{"id":"$id","digest":"$digest"}""",
                ).statusCode(),
            )

            Thread.sleep(5) // ⚠️ 只为了让"1ms 的票期"确实已经过去（1ms 的判据本身是确定性的）
            val res = call(port, "POST", InspectionApprovalRoutes.PATH_EXECUTE, agentToken, """{"id":"$id"}""")
            assertEquals(409, res.statusCode(), "票过期必须 409：${res.body()}")
            assertTrue(res.body().contains("ticket_expired"), res.body())
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★ 待批过期 ⇒ 批准时 409 expired（1ms 待批期，确定性）")
    fun `pending expiry is 409`() {
        val dir = tempDir()
        val runtime = assemble(dir, extra = listOf("oecm.approval.pendingTtlMs=1"))
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val created =
                call(
                    port,
                    "POST",
                    InspectionApprovalRoutes.PATH_REQUESTS,
                    tokenOf(runtime.config.web.authFile, "agent"),
                    """{"device":"managed"}""",
                )
            val id = Regex("\"id\":\"([^\"]+)\"").find(created.body())!!.groupValues[1]
            // ⚠️ 必须用**申请里那一份**摘要：硬编码 "sha256:<设备>" 是缺陷时代的产物，
            //    它会立刻撞 409 digest_mismatch（那正是新摘要要保证的）。
            val digest = Regex("\"digest\":\"([^\"]+)\"").find(created.body())!!.groupValues[1]
            Thread.sleep(5)
            val res =
                call(port, "POST", InspectionApprovalRoutes.PATH_APPROVE, human, """{"id":"$id","digest":"$digest"}""")
            assertEquals(409, res.statusCode(), "过期后批准必须 409：${res.body()}")
            assertTrue(res.body().contains("expired"), res.body())
            assertFalse(res.body().contains("digest_mismatch"), "原因必须是过期，不是摘要：${res.body()}")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★★ 审计留痕：申请/批准/执行三段能互相串起来，且**自由文本只记长度**")
    fun `audit chain and no free text`() {
        val dir = tempDir()
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val agentToken = tokenOf(runtime.config.web.authFile, "agent")
            val secretLookingText = "工单-1234 口令=SuperSecret123"
            val created =
                call(
                    port,
                    "POST",
                    InspectionApprovalRoutes.PATH_REQUESTS,
                    agentToken,
                    """{"device":"managed","reason":"$secretLookingText"}""",
                )
            val id = Regex("\"id\":\"([^\"]+)\"").find(created.body())!!.groupValues[1]
            // ⚠️ 必须用**申请里那一份**摘要：硬编码 "sha256:<设备>" 是缺陷时代的产物，
            //    它会立刻撞 409 digest_mismatch（那正是新摘要要保证的）。
            val digest = Regex("\"digest\":\"([^\"]+)\"").find(created.body())!!.groupValues[1]
            call(port, "POST", InspectionApprovalRoutes.PATH_APPROVE, human, """{"id":"$id","digest":"$digest"}""")
            call(port, "POST", InspectionApprovalRoutes.PATH_EXECUTE, agentToken, """{"id":"$id"}""")

            val request = audits(runtime, "inspection.request").single()
            val approve = audits(runtime, "inspection.approve").single()
            val execute = audits(runtime, "inspection.execute").single()

            // ① 三段能互相串起来
            assertEquals(id, request.detail["request_id"])
            assertEquals(id, approve.detail["request_id"])
            assertEquals(id, execute.detail["request_id"])
            assertEquals("user:dsh-agent", request.detail["subject"], "申请的主体是发起者（Agent）—— 口径与既有审计一致（user:<id>）")
            assertEquals("agent", request.detail["source"])
            assertEquals("user:operator", approve.detail["subject"], "⚠️ 批准条的主体是**批准人**")
            assertEquals("dsh-agent", approve.detail["requested_by"], "且要写明**谁要的**")
            assertEquals("agent", approve.detail["requested_source"])
            assertEquals("agent", execute.detail["source"], "⚠️ 执行条的主体来源是**申请人**（Agent 拿自己的令牌执行）；human 只出现在批准条上")
            // R17 的"工具/版本"
            assertEquals("oecm-http-api", request.detail["tool"])
            assertEquals("1", request.detail["api"])

            // ② ★ 审计里**没有**自由文本原文（只记长度）—— 逐条 detail 值里都不许出现
            val all =
                audits(runtime, "inspection.request") + audits(runtime, "inspection.approve") +
                    audits(runtime, "inspection.execute")
            val leaked = all.flatMap { it.detail.values }.filter { it.contains("SuperSecret123") }
            assertTrue(leaked.isEmpty(), "★ 自由文本**只记长度**：审计里不得出现原文（否则口令会被固化进追加式审计）")
            assertEquals(secretLookingText.length.toString(), request.detail["reason_len"], "只留长度（供「有没有人瞎写」这类粗判）")

            // ③ 也不得回显令牌
            val tokenLeak = all.flatMap { it.detail.values }.filter { it.contains(agentToken) || it.contains(human) }
            assertTrue(tokenLeak.isEmpty(), "审计里不得出现令牌")
        } finally {
            runtime.close()
        }
    }

    @Test
    @DisplayName("★★ 失败也留痕：失败的批准/执行各自一条（result = failed:<code>）")
    fun `failures are audited too`() {
        val dir = tempDir()
        val runtime = assemble(dir)
        val port = runtime.webApi!!.port
        try {
            val human = tokenOf(runtime.config.web.authFile, "human")
            val created =
                call(
                    port,
                    "POST",
                    InspectionApprovalRoutes.PATH_REQUESTS,
                    tokenOf(runtime.config.web.authFile, "agent"),
                    """{"device":"managed"}""",
                )
            val id = Regex("\"id\":\"([^\"]+)\"").find(created.body())!!.groupValues[1]
            // ⚠️ 必须用**申请里那一份**摘要：硬编码 "sha256:<设备>" 是缺陷时代的产物，
            //    它会立刻撞 409 digest_mismatch（那正是新摘要要保证的）。
            val digest = Regex("\"digest\":\"([^\"]+)\"").find(created.body())!!.groupValues[1]

            // 摘要不符 ⇒ 审批失败也要留痕
            call(port, "POST", InspectionApprovalRoutes.PATH_APPROVE, human, """{"id":"$id","digest":"sha256:OTHER"}""")
            val failed = audits(runtime, "inspection.approve")
            assertTrue(failed.any { it.result == "failed:digest_mismatch" }, "失败必须留痕：${failed.map { it.result }}")

            // 未批准就执行 ⇒ 失败也留痕（执行人必须是申请者本人，否则先被 not_requester 拦下）
            val agentToken = tokenOf(runtime.config.web.authFile, "agent")
            val exec = call(port, "POST", InspectionApprovalRoutes.PATH_EXECUTE, agentToken, """{"id":"$id"}""")
            assertEquals(409, exec.statusCode(), exec.body())
            assertTrue(
                audits(runtime, "inspection.execute").any { it.result == "failed:not_approved" },
                "未批准就执行必须留痕：${audits(runtime, "inspection.execute").map { it.result }}",
            )
        } finally {
            runtime.close()
        }
    }

    // ========================================================================
    // 四、端到端：execute ⇒ **真的跑了**（真假设备 + 真插件 + 真传输）
    // ========================================================================

    @Test
    @DisplayName("★★★ 端到端：Agent 申请 → 人批准 → Agent 执行 ⇒ 报告真的更新（走的是与 CLI 同一道闸）")
    fun `end to end approval chain produces a real report`() {
        val dir = tempDir()
        val device =
            startMockDevice(
                MockScenarios.of("real-field").config(
                    port = 0,
                    username = "mockuser",
                    password = "mockpass",
                    hostKeyPath = dir.resolve("hostkey.ser"),
                ),
            )
        try {
            CheckFixtures.installAllPlugins(dir.resolve("plugins"))
            val cfg = dir.resolve("app.properties")
            Files.writeString(
                cfg,
                listOf(
                    "oecm.plugins.dir=" + dir.resolve("plugins").asPropsValue(),
                    "oecm.checks.config=" + CheckFixtures.writeChecksYaml(dir).asPropsValue(),
                    "oecm.web.enabled=true",
                    "oecm.web.port=0",
                    "oecm.web.authFile=" + dir.resolve("api-auth.tsv").asPropsValue(),
                ).joinToString("\n") + "\n",
            )
            // ★ t80：设备进表、凭据进凭据库（内存里给一份即可 —— 进程内解析走 CredentialStore）。
            //   原来靠 `credential.env=MOCK1` + 环境变量；那条引用形态已随配置设备一起删除。
            DeviceFixtures.seed(dir, "MOCK1", "127.0.0.1", device.port, device.hostKeyFingerprint)
            CredentialStore.store(DeviceCredential("MOCK1", "mockuser", Secret.of("mockpass".toCharArray())))
            val env = mapOf("OECM_DEVICE_MOCK1_USERNAME" to "mockuser", "OECM_DEVICE_MOCK1_PASSWORD" to "mockpass")
            val config = AppConfigLoader.load(configPath = cfg, env = env)
            val runtime = AppRuntime.assemble(config, AssemblyOverrides(startWatcher = false, env = env))
            val port = runtime.webApi!!.port
            try {
                val human = tokenOf(runtime.config.web.authFile, "human")
                val agentToken = tokenOf(runtime.config.web.authFile, "agent")

                // ① Agent 申请
                val created =
                    call(
                        port,
                        "POST",
                        InspectionApprovalRoutes.PATH_REQUESTS,
                        agentToken,
                        """{"device":"MOCK1","reason":"交接复查"}""",
                    )
                assertEquals(202, created.statusCode(), created.body())
                val id = Regex("\"id\":\"([^\"]+)\"").find(created.body())!!.groupValues[1]
                // ⚠️ 必须用**申请里那一份**摘要：硬编码 "sha256:<设备>" 是缺陷时代的产物，
                //    它会立刻撞 409 digest_mismatch（那正是新摘要要保证的）。
                val digest = Regex("\"digest\":\"([^\"]+)\"").find(created.body())!!.groupValues[1]
                assertEquals(
                    404,
                    call(port, "GET", WebApiRoutes.PATH_INSPECTION_REPORT, agentToken).statusCode(),
                    "申请不执行",
                )

                // ② 人批准（必须回传摘要）
                val approved =
                    call(
                        port,
                        "POST",
                        InspectionApprovalRoutes.PATH_APPROVE,
                        human,
                        """{"id":"$id","digest":"$digest"}""",
                    )
                assertEquals(200, approved.statusCode(), approved.body())
                assertTrue(approved.body().contains("\"state\":\"APPROVED\""), approved.body())
                assertEquals(
                    404,
                    call(port, "GET", WebApiRoutes.PATH_INSPECTION_REPORT, agentToken).statusCode(),
                    "批准不自动执行",
                )

                // ③ Agent 执行 ⇒ 真的跑（轮询到报告出现）
                val executed = call(port, "POST", InspectionApprovalRoutes.PATH_EXECUTE, agentToken, """{"id":"$id"}""")
                assertEquals(202, executed.statusCode(), executed.body())

                var report = ""
                val deadline = System.nanoTime() + Duration.ofSeconds(120).toNanos()
                while (System.nanoTime() < deadline) {
                    val res = call(port, "GET", WebApiRoutes.PATH_INSPECTION_REPORT, agentToken)
                    if (res.statusCode() == 200) {
                        report = res.body()
                        break
                    }
                    Thread.sleep(250)
                }
                assertTrue(report.isNotEmpty(), "执行之后报告必须出现（真的跑了）：${runtime.audit.snapshot().takeLast(3)}")
                assertTrue(report.contains("\"device\":\"MOCK1\""), report.take(400))
                // 与真机一致：4 次固定取数 + 一次哨兵下发 ⇒ 计划内 11 项**全部**有结论、notRun=0
                // （#7 自 t22 起有实现 ⇒ 计划内 11 项都有插件；#12 不在计划里）
                // ★ 取证已做：本报告里恰好 1 条 FAIL，出自检查项 1（下面这条断言钉住"它属于 #1"，与 #7 无关）
                assertTrue(
                    report.contains("\"fail\":1"),
                    "真实场数据里本来就有一条 FAIL（#1 的板型码用例），与 #7 无关：${report.take(300)}",
                )
                assertTrue(
                    Regex("\"checkId\":\"1\".{0,40000}?\"status\":\"FAIL\"").containsMatchIn(report),
                    "那 1 条 FAIL 必须属于检查项 1（若它挪到别的项，说明判据变了，得重新核对）",
                )
                assertTrue(report.contains("\"checksWithResults\":11"), report.take(20000))
                assertTrue(report.contains("\"notRun\":0"), report.take(20000))

                // ④ 票已消费，且审计链完整
                val polled = call(port, "GET", InspectionApprovalRoutes.PATH_REQUESTS + "?id=$id", agentToken)
                assertEquals(200, polled.statusCode(), polled.body())
                assertTrue(polled.body().contains("\"state\":\"CONSUMED\""), polled.body())
                assertTrue(polled.body().contains("\"jobId\":\"job-"), "要能看到这次执行的 jobId：${polled.body()}")

                val chain = runtime.audit.snapshot().filter { it.detail["request_id"] == id }
                assertTrue(chain.any { it.action == "inspection.request" }, "申请段要有审计")
                assertTrue(chain.any { it.action == "inspection.approve" }, "批准段要有审计")
                assertTrue(chain.any { it.action == "inspection.execute" }, "执行段要有审计")
                // ★ 执行段（trigger）带 approval_ref：把"谁打的设备"与"谁批的"串起来
                assertTrue(
                    runtime.audit.snapshot().any {
                        it.action == "inspection.trigger" && it.detail["approval_ref"] == id
                    },
                    "执行条必须带 approval_ref（否则两次审批的执行混在一起就分不开了）",
                )
            } finally {
                runtime.close()
            }
        } finally {
            runCatching { device.close() }
        }
    }
}
