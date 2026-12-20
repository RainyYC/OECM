/*
 * OECM — app
 * **信任流**（t74 切片③）：probe → 展示 → 人工核对 → confirm（必须回传看到的指纹）
 *
 * ============================================================================
 * 【三条不可让步的规则（用户底线② / P9 / P11）】
 *
 *  1. **不提供 override**：`confirm` 只有在"设备当前没有锚"或"新指纹与已确认的锚**一致**"时才写锚。
 *     若它带着一个**与现有锚不同**的指纹 ⇒ `host_key_mismatch`，并且**不写**。
 *     要改锚 ⇒ 撤销信任 → 重新 probe → 重新 confirm（**三个显式动作**，各有审计）。
 *     "一键接受新指纹"正是中间人最想要的按钮，故它不存在。
 *  2. **没有 TOFU**：动态设备的锚是**必需字段**；没有锚的设备在触发时是
 *     `409 trust_not_confirmed`（P7），在传输层是 `HOST_KEY_UNCONFIGURED`（既有语义）。
 *  3. **confirm 必须回传"看到的那个"指纹**：本服务保留**最近一次 probe 的结果**，
 *     回传与它不一致 ⇒ `fingerprint_mismatch`（防盲签，与 t65 的 digest 规则同形）。
 *     ⚠️ 手填指纹（P11）**允许**（没有 probe 记录时走这条路），但审计里标
 *     `source=manual` 并在文档/界面标注：**它比 probe 弱**（我们没亲眼见过对端）。
 *
 * ============================================================================
 * 【probe 不改纳管状态】`probe` 只做一次 KEX + 取指纹，**不写**任何东西（除了审计与"最近一次"记忆）。
 *  ⇒ 它与纳管的先后是"probe ← 纳管"可以，"probe ⇒ 纳管"不行：纳管发生在 `confirm` 那一刻。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.host.device.DeviceTable
import com.oecm.southbound.transport.netconf.HostKeyPolicy
import com.oecm.southbound.transport.netconf.HostKeyPresentation
import com.oecm.southbound.transport.netconf.HostKeyProbe
import com.oecm.southbound.transport.netconf.HostKeyProbeRequest
import java.time.Clock
import java.time.Instant

/** 最近一次 probe 的记忆（**只存指纹**：公钥散列不是秘密）。 */
internal data class ProbeRecord(
    val fingerprint: String,
    val trusted: Boolean,
    val seenAt: Instant,
)

/** `probe` 的结局。 */
internal sealed interface ProbeOutcome {
    data class Ok(
        val presentation: HostKeyPresentation,
    ) : ProbeOutcome

    /** 对端连不上 / KEX 失败（**是设备侧的问题**，不是我们的 bug）。 */
    data class Unreachable(
        val reason: String,
    ) : ProbeOutcome

    data object NotFound : ProbeOutcome
}

/** `confirm` 的结局。 */
internal sealed interface ConfirmOutcome {
    data class Ok(
        val id: String,
        val fingerprint: String,
        val source: String,
    ) : ConfirmOutcome

    /** 回传的指纹 ≠ **最近一次 probe** 给出的那个（防盲签）。 */
    data class FingerprintMismatch(
        val probed: String,
        val echoed: String,
    ) : ConfirmOutcome

    /** 与**已确认的锚**不同 ⇒ 不写、不提供 override（要改锚先撤销）。 */
    data class HostKeyMismatch(
        val anchored: String,
        val echoed: String,
    ) : ConfirmOutcome

    data object NotFound : ConfirmOutcome
}

/**
 * 信任流服务（进程内状态：最近一次 probe 的指纹按设备保存，重启即清 —— 它只是**防盲签的短期记忆**，
 * 不是信任库；信任库是设备表文件里的 `fingerprint`）。
 */
internal class DeviceTrust(
    private val clock: Clock = Clock.systemUTC(),
    /**
     * **没锚时**"取指纹"用的策略（机制在 [com.oecm.host.device.ProbeTrustAnchor] 里）。
     *
     * ★ 本类**不许**碰文件（t80 的架构约束：存储机制的知识只允许出现在实现/机制类里）
     *   ⇒ 这里只接收一个"策略提供者"，由装配处决定它从哪来。
     */
    private val probeAnchor: com.oecm.host.device.ProbeTrustAnchor,
    /** 测试注入：默认真的去连设备。 */
    private val probeFn: (String, Int, HostKeyPolicy) -> HostKeyPresentation = { host, port, policy ->
        HostKeyProbe.probe(HostKeyProbeRequest(host = host, port = port, hostKeyPolicy = policy))
    },
) {
    private val lastProbe = LinkedHashMap<String, ProbeRecord>()
    private val lock = Any()

    fun remember(
        id: String,
        record: ProbeRecord,
    ) = synchronized(lock) { lastProbe[id] = record }

    fun lastProbeOf(id: String): ProbeRecord? = synchronized(lock) { lastProbe[id] }

    /**
     * 取一次指纹（[probe] 与 [probeHost] 的**唯一** KEX 实现）。
     *
     * ★ 为什么抽出来：两条路的失败分类必须**同口径**（连不上/握手失败都是 `Unreachable`），
     *   各写一份 try/catch 迟早会一边多一句、一边少一句。
     *
     * @param onPresented 拿到对端出示的密钥后、返回之前要做的事（id 版用它记忆"最近一次 probe"）。
     *        ⚠️ 刻意放在 try **里面**：原实现连这一步的异常都归为 `Unreachable`，行为不随重构改变。
     */
    private fun kex(
        host: String,
        port: Int,
        policy: HostKeyPolicy,
        onPresented: (HostKeyPresentation) -> Unit = {},
    ): ProbeOutcome =
        try {
            val presented = probeFn(host, port, policy)
            onPresented(presented)
            ProbeOutcome.Ok(presented)
        } catch (t: Throwable) {
            ProbeOutcome.Unreachable("${t.javaClass.simpleName}: ${t.message ?: "(无详情)"}")
        }

    /** 探一次指纹。★ **不写锚、不改纳管状态**。 */
    fun probe(
        store: DeviceTable,
        id: String,
    ): ProbeOutcome {
        val device = store.get(id) ?: return ProbeOutcome.NotFound
        // 策略：**生产将采用的同一个** —— 有锚就按锚校验（于是"变了"会体现为 trusted=false），
        // 没锚就用空指纹集（presentation 里 trusted=false + 指纹仍然给我们 ⇒ 那正是给人判断的输入）。
        val anchor = device.fingerprint?.takeIf { it.isNotBlank() }
        val policy =
            if (anchor != null) {
                HostKeyPolicy.Fingerprints(setOf(anchor))
            } else {
                // 空信任库：不会写、也不会接受任何东西 —— 只负责把「对端出示了什么」带回来
                probeAnchor.policy()
            }
        return kex(device.host, device.port, policy) { presented ->
            remember(id, ProbeRecord(presented.fingerprint, presented.trusted, Instant.now(clock)))
        }
    }

    /**
     * **无设备**的取指纹（向导的第一步：设备还不存在时先看对端出示了什么）。
     *
     * 与 [probe] 的差别刻意只有三条：
     *  ① **不读、不写设备表**（本函数连 [DeviceTable] 参数都没有）；
     *  ② 没有锚可比 ⇒ 用**空信任库**策略（与"有设备但没锚"那一支完全一样，
     *     于是 `trusted=false` 不是失败，而是"给人判断"的输入）；
     *  ③ **不记忆**最近一次 probe（没有设备 id 可记；之后的 `confirm` 也不会用到它）。
     *
     * ⚠️ 调用方必须**先**校验 host/port：非法值若漏进来，KEX 请求的 `require`
     *    会变成 `Unreachable`（502），而那是**报文错误**（400）—— 分类会错。
     */
    fun probeHost(
        host: String,
        port: Int,
    ): ProbeOutcome = kex(host, port, probeAnchor.policy())

    /**
     * 确认信任锚。
     *
     * @param manual true = 手填（没有 probe 记录，或调用方明确声明）；审计里会标 `source=manual`。
     */
    fun confirm(
        store: DeviceTable,
        id: String,
        fingerprint: String,
        manual: Boolean = false,
    ): ConfirmOutcome {
        val device = store.get(id) ?: return ConfirmOutcome.NotFound
        val echoed = fingerprint.trim()
        require(echoed.isNotEmpty()) { "fingerprint 不得为空" }
        val probed = lastProbeOf(id)
        if (!manual) {
            if (probed == null) {
                // 没探过就要确认 ⇒ 只有显式声明手填才允许（P11）。这里让调用方决定，故回落为"当作手填"由路由传 manual。
                return ConfirmOutcome.FingerprintMismatch(probed = "(未 probe)", echoed = echoed)
            }
            if (probed.fingerprint != echoed) {
                return ConfirmOutcome.FingerprintMismatch(probed = probed.fingerprint, echoed = echoed)
            }
        }
        val anchored = device.fingerprint?.takeIf { it.isNotBlank() }
        if (anchored != null && anchored != echoed) {
            // ★★ 不提供 override：要改锚 = 撤销信任 → 重新 probe → 重新 confirm。
            return ConfirmOutcome.HostKeyMismatch(anchored = anchored, echoed = echoed)
        }
        store.setFingerprint(id, echoed)
        return ConfirmOutcome.Ok(id = id, fingerprint = echoed, source = if (manual) "manual" else "probe")
    }

    /** 撤销信任：回到 `PENDING_TRUST`（**不删设备、不删凭据**）。@return 被撤销的锚（原来没有 ⇒ null） */
    fun revoke(
        store: DeviceTable,
        id: String,
    ): String? {
        val device = store.get(id) ?: return null
        val previous = device.fingerprint
        store.setFingerprint(id, null)
        synchronized(lock) { lastProbe.remove(id) }
        return previous
    }
}
