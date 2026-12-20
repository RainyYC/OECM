/*
 * OECM — host
 * 设备档案（纳管）
 *
 * ============================================================================
 * 【准入面就是这份档案（§9.7 的白名单已删除，t74）】
 *
 *   本文件提供：
 *     [DeviceProfile]    一台纳管设备的全部连接事实（**不含凭据本身**）
 *     [CredentialRef]    凭据的**引用**（§9.2：配置里只有"去哪取"）
 *     [DeviceRegistry]   档案集合 + **建连闸门**
 *     [ConnectDecision]  闸门结论：允许（附凭据与信任锚）/ 拒绝（附**机读原因**与修法）
 *
 *   ★ **"这台设备被纳管"这句话，现在等价于"它在这份档案里"** ——
 *     不再另设"IP 段 + 厂商/型号"的第二层准入（用户裁定 P1 读法 A，见
 *     `docs/Agent动态管理OXC-设计.md` §0.2/§8）。
 *     ⇒ 未登记的 id 一律拒绝（[RefusalReason.UNKNOWN_DEVICE]）；
 *       **删掉白名单放弃了什么**、以及"由谁接住"，逐条写在设计文 §8 的六行表里。
 *
 * ============================================================================
 * 【三条 fail-closed 不变量（都在本文件里被强制，且都有测试钉住）】
 *
 *  1. **缺主机密钥策略 ⇒ 拒绝建连**（与 t12 的传输层默认值一致）。
 *     不会退回「不校验对端」；而**删除白名单之后，这条是仅剩的、能挡住
 *     "对端根本不是它"的机制**。
 *  2. **取不到凭据 ⇒ 拒绝建连**（[RefusalReason.CREDENTIAL_UNAVAILABLE]）。
 *     ⚠️ 白名单在的时候，这条挡的是"没账号连不上"；现在它同时是
 *     "**能打哪些机器**"的**主要**约束之一（凭据 —— §9.2 的最小权限账号）。
 *  3. **档案里没有这个 id ⇒ 拒绝**（[RefusalReason.UNKNOWN_DEVICE]）。
 *     ⇒ **未登记的目标连不上**：这是读法 A 保留的那道"必须显式登记"的闸。
 * ============================================================================
 */
package com.oecm.host.device

import com.oecm.host.security.CredentialStore
import com.oecm.host.security.DeviceCredential
import com.oecm.southbound.transport.netconf.HostKeyPolicy

/**
 * 一台纳管设备的档案。
 *
 * ⚠️ 【凭据不在档案里】[credential] 只是**引用**；口令本体由 [CredentialStore] 持有
 *    （环境变量或凭据库注入，§9.2）。档案是可以进版本库、可以给审计看的对象，
 *    凭据不是——把这两类东西分开，是"配置文件里永远不出现口令"这条约束的落点。
 *
 * ⚠️ 【厂商/型号可以为 null，且**不再参与准入**】真实世界里
 *    整机型号字符串**至今没见过**（§11.2-B4），故"未知"必须是一等状态，
 *    而不是"先用空串凑合"（空串会被白名单当成"不匹配"，但错误信息会说不清原因）。
 */
data class DeviceProfile(
    /** 稳定标识，如 `ocs-1`。运维与审计都用它指代设备。 */
    val id: String,
    /** 设备地址。⚠️ 建议**字面 IPv4**：域名会让「这台是哪台」取决于 DNS（审计里的 device 就成了易变的东西）。 */
    val host: String,
    val port: Int = DEFAULT_PORT,
    /** 凭据**引用**（不是凭据本身，§9.2）。 */
    val credential: CredentialRef,
    /**
     * 对端主机密钥信任锚。
     *
     * ⚠️ null = **未配置** ⇒ [DeviceRegistry] 拒绝建连（不退回"不校验对端"）。
     *    与 app 侧的真机路径同一条语义（t12），只是这里的载体是档案而非 properties。
     */
    val hostKey: HostKeyPolicy? = null,
) {
    init {
        require(id.isNotBlank()) { "设备档案的 id 不得为空" }
        require(host.isNotBlank()) { "设备档案 $id 的 host 不得为空" }
        require(port in 1..65535) { "设备档案 $id 的端口非法：$port" }
        // ⚠️ 不给凭据类型加任何"可空/默认"逃生口：没有凭据引用的档案在建连时必然失败，
        //    那还不如在**构造期**就拒绝——早失败、错得明显。
    }

    /**
     * ★ **设备档案只有 id + 连接信息**（t80）。
     *
     * 厂商/型号**已经从数据结构里删掉**（用户的理由：我们并不关心设备的品牌、型号）：
     * 它们在 t74 删 §9.7 时就已经**不再参与任何判据**（`RefusalReason` 那时是 7→3），
     * 故删起来是干净的 —— 没有"少一个字段就连不上"的隐含依赖。
     * ⚠️ 反过来说：既然没有判据依赖它们，**谁也别再把它加回来当准入条件**
     *    （那是"用元数据当闸门"的老毛病，§9.7 已经栽过一次）。
     */

    companion object {
        /** NETCONF over SSH 的默认端口（§8）。 */
        const val DEFAULT_PORT: Int = 830
    }
}

/**
 * 凭据**引用**（§9.2）。
 *
 * ⚠️ 刻意只保留"去哪取"这两条既有通路，不新造第三条：
 *  - [Store]：`CredentialStore.get(host)` —— 由启动层/凭据库预先装载
 *  - [Env]  ：`CredentialStore.fromEnvironment(host)` —— 环境变量约定
 *    两条都经过 [CredentialStore]，故"口令只在一处、且在进程内存里"这条不变量成立。
 */
sealed interface CredentialRef {
    /** 在凭据库里按 [storeKey] 取（默认就是设备地址）。 */
    data class Store(
        val storeKey: String,
    ) : CredentialRef {
        init {
            require(storeKey.isNotBlank()) { "凭据引用的 storeKey 不得为空" }
        }
    }

    /** 按 [CredentialStore.fromEnvironment] 的命名约定从环境变量取。 */
    data class Env(
        val host: String,
    ) : CredentialRef {
        init {
            require(host.isNotBlank()) { "凭据引用的 host 不得为空" }
        }
    }

    /** 供错误消息/审计显示——**不得**包含任何口令或端口等细节。 */
    fun describe(): String =
        when (this) {
            is Store -> "credential-store:$storeKey"
            is Env -> "env:OECM_DEVICE_<host>_USERNAME/_PASSWORD($host)"
        }
}

/**
 * 建连结论。
 *
 * ⚠️ 与 [AdmissionDecision] 一样：拒绝时**必须**能机读（[RefusalReason]）
 *    且必须说清**怎么改**（[Refused.fixHint]）。"拒绝接入"而不知原因，
 *    运维会去查网络、查凭据、查防火墙，而真正的原因可能是白名单少写一行。
 */
sealed interface ConnectDecision {
    /** 允许建连：调用方拿到地址、凭据与信任锚就能建链（本类不建链，§6.2 的分工）。 */
    data class Allowed(
        val profile: DeviceProfile,
        val credential: DeviceCredential,
        val hostKey: HostKeyPolicy,
    ) : ConnectDecision

    /** 拒绝建连。 */
    data class Refused(
        val id: String,
        val reason: RefusalReason,
        /** 人读的细节（含相关配置原文，便于比对）。 */
        val detail: String,
        /** 下一步动作。 */
        val fixHint: String,
    ) : ConnectDecision
}

/**
 * 拒绝原因（**机读**闭集）。
 *
 * ⚠️ 这些值会被启动流程/运维脚本用来决定动作，故**不加** `OTHER` 之类的兜底值：
 *    新增一种拒绝，就该在类型上新增一项，而不是塞进"其它"。
 */
enum class RefusalReason {
    /** 档案里没有这个 id。 */
    UNKNOWN_DEVICE,

    /** ★ 未配置对端主机密钥信任锚 ⇒ 拒绝建连（t12 语义，不退回"不校验"）。 */
    HOST_KEY_UNCONFIGURED,

    /** §9.2：取不到凭据（环境变量/凭据库里没有）——**删除 §9.7 之后，这也是「能打哪些机器」的主要约束之一**。 */
    CREDENTIAL_UNAVAILABLE,
}

/**
 * 设备档案表 + 建连闸门。
 *
 * ⚠️ 本类**不做**：建链、重试、读设备。它只回答"这台能不能连、连它需要什么"。
 *    分工来自 §6.2：档案与准入是 host 的职责，建链是 session/传输层的事。
 */
class DeviceRegistry private constructor(
    private val profiles: Map<String, DeviceProfile>,
) {
    /** 在册设备 id（排序后，便于输出与对照）。 */
    val ids: List<String> get() = profiles.keys.sorted()

    fun profile(id: String): DeviceProfile? = profiles[id]

    /**
     * 建连闸门。**三项全过才允许**，任一项不过即拒绝：
     *
     *  1. 档案存在（[RefusalReason.UNKNOWN_DEVICE]）—— 读法 A：**登记即准入**
     *  2. 信任锚已配置（[RefusalReason.HOST_KEY_UNCONFIGURED]）—— §9.2 不退回「不校验对端」
     *  3. 凭据可取（[RefusalReason.CREDENTIAL_UNAVAILABLE]）—— §9.2 最小权限账号
     *
     * ⚠️ §9.7 的「IP 段 + 厂商 + 型号」三维**已删除**（t74，用户裁定 P1 读法 A）。
     *    被删掉的四个机读原因（IP_NOT_ALLOWED / VENDOR_NOT_ALLOWED / MODEL_NOT_ALLOWED /
     *    MODEL_UNKNOWN）**不再产生**；删掉之后谁在约束「能打哪些设备」、以及**放弃了什么**，
     *    逐条写在 `docs/Agent动态管理OXC-设计.md` §8（「A 挡 X 挡不住 Y，Y 由 B 挡」）。
     *
     * @param env 凭据环境（测试注入用；生产走 [System.getenv]）。
     */
    fun decide(
        id: String,
        env: (String) -> String? = System::getenv,
    ): ConnectDecision {
        val profile =
            profiles[id]
                ?: return ConnectDecision.Refused(
                    id = id,
                    reason = RefusalReason.UNKNOWN_DEVICE,
                    detail = "档案里没有设备 $id。当前在册：${ids.ifEmpty { listOf("（无）") }.joinToString("、")}",
                    fixHint = "先在设备档案里登记这台（id/host/凭据引用/信任锚/厂商/型号），再用它的 id 接入。",
                )

        // ---- 信任锚（t12：未配置即拒连）----
        val hostKey =
            profile.hostKey ?: return ConnectDecision.Refused(
                id = id,
                reason = RefusalReason.HOST_KEY_UNCONFIGURED,
                detail = "设备 ${profile.id}（${profile.host}:${profile.port}）的档案里没有对端主机密钥策略。",
                // ⚠️ 纯文本契约（DisplayText）：这里**不得**出现 markdown 记号（`**` 之类）——
                //    本仓有一条用例盯着 detail/fixHint 的纯文本性，它抓到过这一处。
                fixHint =
                    "在档案里给出三者之一：known_hosts（推荐）、指纹白名单、TOFU。" +
                        "⚠️ 不会退回「不校验对端」：§9.2 的最小权限账号拦不住中间人，" +
                        "而 §9.7 的白名单已经删除（t74）——对端身份现在只由这一条把关。",
            )

        // ---- 凭据（§9.2：只从 CredentialStore 取）----
        val credential =
            resolveCredential(profile.credential, env) ?: return ConnectDecision.Refused(
                id = id,
                reason = RefusalReason.CREDENTIAL_UNAVAILABLE,
                detail = "设备 ${profile.id} 的凭据取不到（引用：${profile.credential.describe()}）。",
                fixHint =
                    "把凭据注入进程（环境变量或凭据库），不要写进配置文件（§9.2）。" +
                        "环境变量命名见 CredentialStore.fromEnvironment 的说明。",
            )

        return ConnectDecision.Allowed(profile = profile, credential = credential, hostKey = hostKey)
    }

    /**
     * 解析凭据引用（§9.2：**只**从 `CredentialStore` 取）。
     *
     * ⚠️ `Store` 分支在库里没有时**不**退回环境变量：两条通路都得逞会让"凭据从哪来"
     *    变得不可审计（同一条引用在两次运行里可能取了两个不同的口令）。
     */
    private fun resolveCredential(
        ref: CredentialRef,
        env: (String) -> String?,
    ): DeviceCredential? =
        when (ref) {
            is CredentialRef.Store -> CredentialStore.get(ref.storeKey)
            is CredentialRef.Env -> CredentialStore.get(ref.host) ?: CredentialStore.fromEnvironment(ref.host, env)
        }

    companion object {
        /**
         * 构造档案表。
         *
         * ⚠️ id 重复**直接拒绝构造**（而不是后者覆盖前者）：档案表是"单一事实来源"，
         *    一个 id 两份档案意味着"连的是哪台"取决于加载顺序——这种不确定性
         *    在事故复盘时是灾难。
         */
        fun of(profiles: List<DeviceProfile>): DeviceRegistry {
            val duplicated =
                profiles
                    .groupingBy { it.id }
                    .eachCount()
                    .filterValues { it > 1 }
                    .keys
            require(duplicated.isEmpty()) {
                "设备档案 id 重复：${duplicated.sorted()}。一个 id 只能有一份档案（单一事实来源）。"
            }
            return DeviceRegistry(profiles.associateBy { it.id })
        }
    }
}
