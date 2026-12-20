/*
 * OECM — session (test)
 * 假设备：模拟 candidate / running 与 pending confirmed 的状态机
 *
 * ============================================================================
 * 为什么需要一个"有状态"的假设备，而不是一个记录报文的桩
 * ============================================================================
 * §4.6 的三条实测约束里，有两条**是关于设备状态的**：
 *   - pending confirmed 存活期内 delete 报 "resource already is in use"（§4.6-2）
 *   - 超时未确认时设备自己回滚（§4.6-1）
 *
 * 如果假设备只是"收到报文就返回 ok"，这两条就【无法被测】——
 * 测试会变成"断言我们发了某种报文"，而真正要验证的是
 * "我们的写路径在设备处于 pending 状态时不会去 delete"。
 * 后者需要一个会记住自己处于 pending 的假设备。
 *
 * ⚠️ 本假设备的行为【按 §1.4 边界如实建模】，不自行发挥（§11.8 G3）：
 *    - 成功 get 回复无 <ok/>（<ok/> 是 edit-config 的回复）
 *    - 未知/非法形态按真机错误字符串返回，便于断言"我们不会触发它"
 * ============================================================================
 */
package com.oecm.session

import com.oecm.plugin.Reply
import com.oecm.plugin.Rpc
import com.oecm.southbound.model.DeviceRef
import java.time.Clock
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 设备侧对一次 edit-config 的处理结果。 */
sealed interface EditOutcome {
    data class Accepted(
        val node: String,
    ) : EditOutcome

    /** §4.6-2 的 in-use 拒绝。 */
    data class InUse(
        val node: String,
    ) : EditOutcome

    /** §4.6-3 的报文形态错误。 */
    data object InvalidConfirmed : EditOutcome
}

/**
 * 假设备。
 *
 * 维护三样状态：candidate 暂存、running 已提交、pending confirmed（含到期时刻）。
 */
open class FakeNetconfDevice(
    val device: DeviceRef,
    val sessionId: String = "sess-${device.opaqueId}",
    /** 设备侧时钟。测试可与写通道共用同一个可推进的时钟，避免"两边到期时刻不同步"。 */
    private val clock: Clock = Clock.systemUTC(),
) {
    /** candidate 中已下发但未提交的节点。 */
    val candidate: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap
            .newKeySet()

    /** running 中已生效的节点。 */
    val running: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap
            .newKeySet()

    /**
     * 设备侧 running 里每个**节点**的完整 XML（值）。
     *
     * ⚠️ 为什么需要它（t18）：写路径的成功判据改成了**读回校验**，而读回要看到
     *    "叶名=值"，不能只看到节点名。真机的 `get-config` 回的就是配置值本身，
     *    假设备若只记节点名，读回校验就永远不可能通过——那是假设备失真，不是实现错。
     */
    val runningXml: MutableMap<String, String> = java.util.concurrent.ConcurrentHashMap()

    /** candidate 里每个节点的 XML（值）。 */
    val candidateXml: MutableMap<String, String> = java.util.concurrent.ConcurrentHashMap()

    /**
     * confirmed-commit **生效前**的原像（用于模拟"超时未确认 ⇒ 设备回滚"，§4.6-1）。
     *
     * ⚠️⚠️ t18 更正：真机 R2 实测 **断会话不会回滚**（≈隐式确认）。
     *    故 confirmed-commit 在本假设备里**立即把候选落到 running**（与真机一致），
     *    这里的原像只在"会话还活着、但确认超时"这条路径上被用来回滚。
     */
    private var preRunning: Set<String>? = null
    private var preCandidate: Set<String>? = null
    private var preRunningXml: Map<String, String>? = null
    private var preCandidateXml: Map<String, String>? = null

    /** 设备侧收到的全部 RPC（原文，供报文形态断言）。 */
    val received: MutableList<Rpc> = CopyOnWriteArrayList()

    /** 设备侧对每次 edit-config 的处理结果，按序。 */
    val editOutcomes: MutableList<EditOutcome> = CopyOnWriteArrayList()

    /** 非交互模式下：收到 confirmed commit 时立即判定为已超时并在下一次访问时归零。 */
    @Volatile
    var pendingConfirmedDeadline: Instant? = null

    @Volatile
    var pendingConfirmedAction: String? = null

    /** confirmed commit 次数。 */
    val confirmedCommits = AtomicInteger(0)

    /** 普通 commit 次数。 */
    val plainCommits = AtomicInteger(0)

    /** delete 被 in-use 拒绝的次数（正确实现下应为 0）。 */
    val inUseRejections = AtomicInteger(0)

    /** 报文形态错误次数（正确实现下应为 0）。 */
    val invalidConfirmedErrors = AtomicInteger(0)

    /**
     * 是否处于"有 pending confirmed 且未过期"。
     *
     * ⚠️ 这个判定是 §4.6-2 的核心：**设备侧**在 pending 存活期内拒绝 delete。
     *    注意我们不能只靠客户端自己记账——真机上这个状态是设备持有的，
     *    客户端漏记一次就会撞上 in-use 错误。
     */
    fun hasLivePending(now: Instant = clock.instant()): Boolean =
        pendingConfirmedDeadline?.let { now.isBefore(it) } ?: false

    /**
     * 设备侧的**超时**回滚（§4.6-1：会话还活着、确认超时 ⇒ 回到 confirmed-commit 之前的原像）。
     *
     * ⚠️ 它**不**模拟"断会话回滚"：真机 R2 实测断会话不会回滚（≈隐式确认），
     *    所以断连路径在这里就是"什么都不发生"——正是要防的那个错觉。
     */
    fun autoRollbackIfExpired(now: Instant = clock.instant()): Boolean {
        val deadline = pendingConfirmedDeadline ?: return false
        if (!now.isBefore(deadline)) {
            preRunning?.let {
                running.clear()
                running.addAll(it)
            }
            preCandidate?.let {
                candidate.clear()
                candidate.addAll(it)
            }
            preRunningXml?.let {
                runningXml.clear()
                runningXml.putAll(it)
            }
            preCandidateXml?.let {
                candidateXml.clear()
                candidateXml.putAll(it)
            }
            preRunning = null
            preCandidate = null
            preRunningXml = null
            preCandidateXml = null
            pendingConfirmedDeadline = null
            pendingConfirmedAction = null
            return true
        }
        return false
    }

    fun commit(): Boolean {
        applyCandidate()
        plainCommits.incrementAndGet()
        pendingConfirmedDeadline = null // 确认后设备不再处于 pending
        pendingConfirmedAction = null
        preRunning = null
        preCandidate = null
        preRunningXml = null
        preCandidateXml = null
        return true
    }

    /** 把 candidate 落到 running（真机语义：commit 立即生效；confirmed 只是多了回滚窗口）。 */
    private fun applyCandidate() {
        running.addAll(candidate)
        runningXml.putAll(candidateXml)
        candidate.clear()
        candidateXml.clear()
    }

    /**
     * 处理一次 RPC。**这是假设备的全部行为**，供 [FakeDeviceHost] 调用。
     */
    open fun handle(rpc: Rpc): ReplyOrError {
        received.add(rpc)
        // 设备侧超时自动回滚：任何交互前先结算一次（§4.6-1）
        autoRollbackIfExpired()

        val xml = rpc.xml
        return when {
            xml.contains("<get-config") -> {
                // ⚠️ §1.4-1：成功 get 回复【无 <ok/>】；<ok/> 是 edit-config 的回复。
                // ⚠️ t18：读回校验要看到"叶名=值"，故这里回**节点 XML**（runningXml）；
                //    没有 XML 记录的节点退回 `<name/>`（老用例手塞 `running` 的写法仍可用）。
                // ⚠️ 同时**尊重过滤器**：只回被请求的节点。真机就是按过滤器回的；
                //    若不尊重，"删掉之后读回为空"这条根本测不出来（会把别的节点回回来）。
                val filterNames = filterTopLevelNames(xml)
                val selected = if (filterNames.isEmpty()) running.toList() else filterNames
                val body =
                    selected.joinToString("") { name ->
                        runningXml[name] ?: if (running.contains(name)) "<$name/>" else ""
                    }
                ReplyOrError.Ok(Reply(xml = "<rpc-reply><data>$body</data></rpc-reply>", elapsedMillis = 1))
            }

            xml.contains("<commit") -> handleCommit(xml)

            xml.contains("<edit-config") -> handleEdit(xml)

            else -> ReplyOrError.Error("unknown rpc: ${rpc.label}")
        }
    }

    private fun handleCommit(xml: String): ReplyOrError {
        // ⚠️ §4.6-3 实测形态校验：写 <confirmed>true</confirmed> 设备报
        //    "Invalid empty value length 4"。
        //    这里如实复现该行为，使"我们的报文形态错了"能被测试抓住，
        //    而不是只有真机才能发现。
        if (xml.contains(NetconfXml.PROHIBITED_CONFIRMED_TRUE)) {
            invalidConfirmedErrors.incrementAndGet()
            return ReplyOrError.Error("Invalid empty value length 4")
        }
        val isConfirmed = xml.contains(NetconfXml.CONFIRMED_EMPTY)
        return if (isConfirmed) {
            confirmedCommits.incrementAndGet()
            // 取出 confirm-timeout，记录到期时刻（设备侧自己计时）
            val timeout =
                Regex("<confirm-timeout>(\\d+)</confirm-timeout>")
                    .find(xml)
                    ?.groupValues
                    ?.get(1)
                    ?.toLongOrNull() ?: 600L
            // ★ t18：confirmed-commit **立即把候选落到 running**（真机 R2 实测：
            //    commit confirmed 之后值就是生效的，断会话也不会回滚）。
            //    旧模型"确认前 running 不变"是错误假设——它会让读回校验永远失败，
            //    也会让"没确认就安全"的错觉留在测试里。
            applyCandidate()
            pendingConfirmedDeadline = clock.instant().plusSeconds(timeout)
            pendingConfirmedAction = "confirmed"
            ReplyOrError.Ok(Reply(xml = "<ok/>", elapsedMillis = 1))
        } else {
            commit()
            ReplyOrError.Ok(Reply(xml = "<ok/>", elapsedMillis = 1))
        }
    }

    private fun handleEdit(xml: String): ReplyOrError {
        // ⚠️ 这里用正则做极简解析：本假设备只处理我们自己生成的报文，
        //    不是攻击面。真正的 XML 解析在 southbound 的解析器里（§13）。
        // ⚠️ 复用生产侧的判据，而不是在测试里另写一份正则：
        //    两份判据必然漂移，而"测试的判据比实现宽松"会让
        //    "delete 真的发出去了"这件事测不出来。
        val deletes = NetconfXml.deletedNodes(xml)

        if (deletes.isNotEmpty()) {
            // ⚠️ §4.6-2 实测：pending confirmed 存活期内 delete 报
            //    "The request requires a resource that already is in use"。
            if (hasLivePending()) {
                inUseRejections.incrementAndGet()
                return ReplyOrError.Error("The request requires a resource that already is in use")
            }
            deletes.forEach {
                running.remove(it)
                candidate.remove(it)
                runningXml.remove(it)
                candidateXml.remove(it)
            }
            editOutcomes.add(EditOutcome.Accepted(deletes.joinToString(",")))
            return ReplyOrError.Ok(Reply(xml = "<ok/>", elapsedMillis = 1))
        }

        // merge 语义：新增节点进 candidate。
        // ⚠️ 只取 <config> 的【直接子元素】作为节点名，否则会把叶节点
        //    （src-port / dst-port 等）也当成顶层节点，与真机语义不符。
        val topLevel =
            Regex("""<config>\s*<([A-Za-z][A-Za-z0-9\-_]*)""")
                .find(xml)
                ?.groupValues
                ?.get(1)
        if (topLevel != null) {
            // ★ 在**这次写之前**拍原像（超时回滚要回到写之前，而不是回到 commit 之前：
            //   回到 commit 之前会留下 candidate 残留，而真机回滚后是无残留的）
            if (preRunning == null) {
                preRunning = running.toSet()
                preCandidate = candidate.toSet()
                preRunningXml = HashMap(runningXml)
                preCandidateXml = HashMap(candidateXml)
            }
            candidate.add(topLevel)
            // ★ 记住这个节点的**值**（读回校验用）：真机 get-config 回的就是配置值
            Regex("<config>(.*)</config>", RegexOption.DOT_MATCHES_ALL)
                .find(xml)
                ?.groupValues
                ?.get(1)
                ?.trim()
                ?.let { candidateXml[topLevel] = it }
            editOutcomes.add(EditOutcome.Accepted(topLevel))
        }
        return ReplyOrError.Ok(Reply(xml = "<ok/>", elapsedMillis = 1))
    }

    /**
     * 从 get-config 报文里取**过滤器请求的顶层节点名**。
     *
     * ⚠️ 极简正则：本假设备只处理我们自己生成的报文（`NetconfXml.getConfig` 生成
     *    `<filter type="subtree"><path/></filter>`），不是攻击面。
     */
    private fun filterTopLevelNames(xml: String): List<String> {
        val filter =
            Regex("""<filter type="subtree">(.*?)</filter>""", RegexOption.DOT_MATCHES_ALL)
                .find(xml)
                ?.groupValues
                ?.get(1) ?: return emptyList()
        return Regex("""<([A-Za-z_][\w.\-:]*)\s*/?>""")
            .findAll(filter)
            .map { it.groupValues[1].substringAfterLast(':') }
            .toList()
    }

    /** 设备侧回复：成功或错误。 */
    sealed interface ReplyOrError {
        data class Ok(
            val reply: Reply,
        ) : ReplyOrError

        /** 错误消息即真机的错误字符串（供断言"我们没触发它"）。 */
        data class Error(
            val message: String,
        ) : ReplyOrError
    }
}

/**
 * 把假设备接到仲裁器上：提供 [SessionFactory]，并让会话的 rpc 打到设备状态机。
 *
 * ⚠️ 这样装配的好处是：写路径测试跑的是【真实】的仲裁器（含串行化与
 *    会话复用），而不是绕过它直接调 WriteChannel。若绕过，
 *    "写路径也受单设备串行约束"这条就无从验证。
 */
class FakeDeviceHost(
    val devices: Map<DeviceRef, FakeNetconfDevice>,
    val latencyMillis: Long = 0,
) {
    /** 已建立的会话（按设备）。 */
    val sessions = java.util.concurrent.ConcurrentHashMap<DeviceRef, TestSession>()

    /** 建链次数。 */
    val opens = java.util.concurrent.ConcurrentHashMap<DeviceRef, AtomicInteger>()

    val factory =
        SessionFactory { device ->
            val fake = devices[device] ?: throw RuntimeException("未纳管设备：$device")
            opens.computeIfAbsent(device) { AtomicInteger(0) }.incrementAndGet()
            TestSession(fake, latencyMillis).also { sessions[device] = it }
        }

    fun openCountOf(device: DeviceRef): Int = opens[device]?.get() ?: 0

    /** 打到假设备状态机的会话实现。 */
    inner class TestSession(
        private val fakeDevice: FakeNetconfDevice,
        private val latencyMillis: Long,
    ) : NetconfSession {
        override val sessionId: String = fakeDevice.sessionId
        override val device: DeviceRef = fakeDevice.device
        override val openedAt: Instant = Instant.now()

        @Volatile
        override var lastUsedAt: Instant = openedAt

        private val open = AtomicBoolean(true)
        override val isOpen: Boolean get() = open.get()

        override suspend fun rpc(request: Rpc): Reply {
            if (latencyMillis > 0) kotlinx.coroutines.delay(latencyMillis)
            return when (val outcome = fakeDevice.handle(request)) {
                is FakeNetconfDevice.ReplyOrError.Ok -> outcome.reply
                is FakeNetconfDevice.ReplyOrError.Error -> throw DeviceErrorException(outcome.message)
            }
        }

        override fun close() {
            open.set(false)
        }
    }
}

/** 设备侧返回的错误（消息即真机的错误字符串）。 */
class DeviceErrorException(
    message: String,
) : RuntimeException(message)

/** 便捷构造。 */
fun fakeDevice(name: String): FakeNetconfDevice = FakeNetconfDevice(dev(name))
