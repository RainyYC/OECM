/*
 * NMLite — host
 * 设备档案（纳管）
 *
 * ============================================================================
 * 【这是什么，为什么它与 §9.7 的白名单是两件事】
 *
 * [DeviceWhitelist] 回答的是"**允不允许**这台设备接入"（准入判定，纯策略）。
 * 它不知道"device id → 连哪台、用什么凭据、信不信对端的主机密钥"——
 * 那是**档案**要回答的。没有档案，运维只能把地址与凭据散落在命令行/环境变量里，
 * 而"这台是哪台、它该信谁"没有任何单一事实来源。
 *
 * 本文件提供：
 *   [DeviceProfile]    一台纳管设备的全部连接事实（**不含凭据本身**）
 *   [CredentialRef]    凭据的**引用**（§9.2：配置里只有"去哪取"）
 *   [DeviceRegistry]   档案集合 + 把档案与白名单接起来的**建连闸门**
 *   [ConnectDecision]  闸门结论：允许（附凭据与信任锚）/ 拒绝（附**机读原因**与修法）
 *
 * ============================================================================
 * 【三条 fail-closed 不变量（都在本文件里被强制，且都有测试钉住）】
 *
 *  1. **缺主机密钥策略 ⇒ 拒绝建连**（与 t12 的传输层默认值一致）。
 *     不会退回「不校验对端」——§9.2（最小权限账号）限制的是"认证后能干什么"、
 *     §9.7（白名单）限制的是"连哪些地址"，**两者都拦不住中间人**。
 *
 *  2. **§9.7 三维（IP 段 + 厂商 + 型号）不全 ⇒ 拒绝建连**。
 *     空白名单拒绝一切；厂商/型号未知同样拒绝——「未知」在接入流程里最常见的成因
 *     是"设备回复没解析出来"，把它当放行条件，等于让解析失败变成一条绕过白名单的路径。
 *
 *  3. **§11.2-B4：整机型号字符串真机从未见过**（只有板卡型号）。
 *     档案**必须能表达"型号未知"**（[DeviceProfile.model] = null），
 *     而这必须表现为**连不上**，不是"跳过型号校验"。
 *     故 [RefusalReason.MODEL_UNKNOWN] 与 [RefusalReason.MODEL_NOT_ALLOWED] **分开**：
 *     前者的修法是"去拿到整机型号并登记"，后者是"这台不该纳管"——两件事，别混。
 * ============================================================================
 */
package com.nmlite.host.device

import com.nmlite.host.security.CredentialStore
import com.nmlite.host.security.DeviceCredential
import com.nmlite.host.whitelist.AdmissionDecision
import com.nmlite.host.whitelist.AdmissionRequest
import com.nmlite.host.whitelist.DeviceWhitelist
import com.nmlite.southbound.transport.netconf.HostKeyPolicy

/**
 * 一台纳管设备的档案。
 *
 * ⚠️ 【凭据不在档案里】[credential] 只是**引用**；口令本体由 [CredentialStore] 持有
 *    （环境变量或凭据库注入，§9.2）。档案是可以进版本库、可以给审计看的对象，
 *    凭据不是——把这两类东西分开，是"配置文件里永远不出现口令"这条约束的落点。
 *
 * ⚠️ 【厂商/型号可以为 null】见 [RefusalReason.MODEL_UNKNOWN]：真实世界里
 *    整机型号字符串**至今没见过**（§11.2-B4），故"未知"必须是一等状态，
 *    而不是"先用空串凑合"（空串会被白名单当成"不匹配"，但错误信息会说不清原因）。
 */
data class DeviceProfile(
    /** 稳定标识，如 `ocs-1`。运维与审计都用它指代设备。 */
    val id: String,
    /** 设备地址。⚠️ 必须是**字面 IPv4**：白名单要吃它，域名等于允许 DNS 劫持绕过 §9.7。 */
    val host: String,
    val port: Int = DEFAULT_PORT,
    /** 厂商，如 `huawei`；未知传 null（→ 拒绝接入，不是放行）。 */
    val vendor: String? = null,
    /** 型号（**整机型号**，非板卡型号）；未知传 null（→ 即 §11.2-B4 的当前状态）。 */
    val model: String? = null,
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
        require(vendor == null || vendor.isNotBlank()) { "设备档案 $id 的厂商写了空串：要么给值，要么传 null 表示未知" }
        require(model == null || model.isNotBlank()) { "设备档案 $id 的型号写了空串：要么给值，要么传 null 表示未知" }
        // ⚠️ 不给凭据类型加任何"可空/默认"逃生口：没有凭据引用的档案在建连时必然失败，
        //    那还不如在**构造期**就拒绝——早失败、错得明显。
    }

    /** §9.7 的准入申请（把档案里登记的三要素原样交出去，**不做任何补全**）。 */
    fun admissionRequest(): AdmissionRequest = AdmissionRequest(host = host, vendor = vendor, model = model)

    /** 三要素是否齐全（缺任一维 ⇒ 白名单无法通过 ⇒ 必然连不上）。 */
    val isFullyEnumerated: Boolean get() = vendor != null && model != null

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
    data class Store(val storeKey: String) : CredentialRef {
        init {
            require(storeKey.isNotBlank()) { "凭据引用的 storeKey 不得为空" }
        }
    }

    /** 按 [CredentialStore.fromEnvironment] 的命名约定从环境变量取。 */
    data class Env(val host: String) : CredentialRef {
        init {
            require(host.isNotBlank()) { "凭据引用的 host 不得为空" }
        }
    }

    /** 供错误消息/审计显示——**不得**包含任何口令或端口等细节。 */
    fun describe(): String = when (this) {
        is Store -> "credential-store:$storeKey"
        is Env -> "env:NMLITE_DEVICE_<host>_USERNAME/_PASSWORD($host)"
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

    /** §9.7-1：IP 不在任何允许的段内（**建连前**就该拦下）。 */
    IP_NOT_ALLOWED,

    /** §9.7-2：厂商不在白名单内。 */
    VENDOR_NOT_ALLOWED,

    /** §9.7-3：型号不在该厂商的白名单内（**已知**的型号，只是不允许）。 */
    MODEL_NOT_ALLOWED,

    /**
     * ★ §11.2-B4：**型号未知**（整机型号字符串真机从未见过，只有板卡型号）。
     *
     * ⚠️ 与 [MODEL_NOT_ALLOWED] 分开的理由：修法不同。
     *    本项要"去拿到整机型号并登记（档案 + 白名单两处都要）"，
     *    而 MODEL_NOT_ALLOWED 是"这台就不该纳管"。
     *    合成一项会让运维对着"型号不允许"去改白名单——而正确动作是先去量设备。
     */
    MODEL_UNKNOWN,

    /** ★ 未配置对端主机密钥信任锚 ⇒ 拒绝建连（t12 语义，不退回"不校验"）。 */
    HOST_KEY_UNCONFIGURED,

    /** §9.2：取不到凭据（环境变量/凭据库里没有）。 */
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
    val whitelist: DeviceWhitelist,
) {

    /** 在册设备 id（排序后，便于输出与对照）。 */
    val ids: List<String> get() = profiles.keys.sorted()

    fun profile(id: String): DeviceProfile? = profiles[id]

    /**
     * 建连闸门。**五项全过才允许**，任一项不过即拒绝：
     *
     *  1. 档案存在（[RefusalReason.UNKNOWN_DEVICE]）
     *  2. §9.7-1 IP 段预检（[RefusalReason.IP_NOT_ALLOWED]）
     *  3. 信任锚已配置（[RefusalReason.HOST_KEY_UNCONFIGURED]）
     *  4. 凭据可取（[RefusalReason.CREDENTIAL_UNAVAILABLE]）
     *  5. §9.7-2/3 厂商与型号**已知且**在白名单内
     *     （[RefusalReason.MODEL_UNKNOWN] / [RefusalReason.VENDOR_NOT_ALLOWED] / [RefusalReason.MODEL_NOT_ALLOWED]）
     *
     * ⚠️ 第 5 条**在连之前**就要过：白名单是 AND 语义，而厂商/型号未知时它**永远不可能**通过。
     *    若把这一条推迟到"连上之后再判"，就会出现"先建链（可能已递口令）再拒绝"——
     *    对中间人来说，口令已经拿到手了。
     *
     * @param env 凭据环境（测试注入用；生产走 [System.getenv]）。
     */
    fun decide(id: String, env: (String) -> String? = System::getenv): ConnectDecision {
        val profile = profiles[id]
            ?: return ConnectDecision.Refused(
                id = id,
                reason = RefusalReason.UNKNOWN_DEVICE,
                detail = "档案里没有设备 $id。当前在册：${ids.ifEmpty { listOf("（无）") }.joinToString("、")}",
                fixHint = "先在设备档案里登记这台（id/host/凭据引用/信任锚/厂商/型号），再用它的 id 接入。",
            )

        // ---- §9.7-1：IP 段（建连前）----
        when (val ip = whitelist.preCheck(profile.host)) {
            is AdmissionDecision.IpNotAllowed -> return ConnectDecision.Refused(
                id = id,
                reason = RefusalReason.IP_NOT_ALLOWED,
                detail = "设备 ${profile.id}（${profile.host}）不在任何允许的 IP 段内。" +
                    "允许的段：${ip.allowedSegments.ifEmpty { listOf("（空白名单 = 拒绝一切，fail-closed）") }.joinToString("、")}",
                fixHint = "确认真需要纳管后，把该地址所在的段加进 §9.7 白名单。" +
                    "⚠️ 空白名单是刻意的拒绝一切：一次配置加载失败不该等于「全放行」。",
            )
            else -> Unit
        }

        // ---- 信任锚（t12：未配置即拒连）----
        val hostKey = profile.hostKey ?: return ConnectDecision.Refused(
            id = id,
            reason = RefusalReason.HOST_KEY_UNCONFIGURED,
            detail = "设备 ${profile.id}（${profile.host}:${profile.port}）的档案里没有对端主机密钥策略。",
            fixHint = "在档案里给出三者之一：known_hosts（推荐）、指纹白名单、TOFU。" +
                "⚠️ 不会退回「不校验对端」：§9.2 的最小权限账号与 §9.7 的白名单都拦不住中间人。",
        )

        // ---- 凭据（§9.2：只从 CredentialStore 取）----
        val credential = resolveCredential(profile.credential, env) ?: return ConnectDecision.Refused(
            id = id,
            reason = RefusalReason.CREDENTIAL_UNAVAILABLE,
            detail = "设备 ${profile.id} 的凭据取不到（引用：${profile.credential.describe()}）。",
            fixHint = "把凭据注入进程（环境变量或凭据库），**不要**写进配置文件（§9.2）。" +
                "环境变量命名见 CredentialStore.fromEnvironment 的说明。",
        )

        // ---- §9.7-2/3：厂商 + 型号（未知同样是拒绝，且原因要分开）----
        if (profile.vendor == null) {
            return ConnectDecision.Refused(
                id = id,
                reason = RefusalReason.VENDOR_NOT_ALLOWED,
                detail = "设备 ${profile.id} 的档案里厂商未知（null），而 §9.7 的准入是 IP+厂商+型号的**合取**，" +
                    "未知维度永远无法满足。允许的厂商：${whitelist.allowedVendors.ifEmpty { listOf("（空）") }.joinToString("、")}",
                fixHint = "登记该设备的厂商（可用带外手段确认），并确认它在该厂商白名单里。",
            )
        }
        if (profile.model == null) {
            // ★ §11.2-B4：这是"真机从未见过整机型号"的当前状态，不是运维写错了什么
            return ConnectDecision.Refused(
                id = id,
                reason = RefusalReason.MODEL_UNKNOWN,
                detail = "设备 ${profile.id} 的档案里型号未知（null）。§11.2-B4：整机型号字符串**真机从未见过**" +
                    "（现有一切「型号」都是板卡型号），故它当前必须表现为**连不上**。" +
                    "厂商 ${profile.vendor} 的白名单型号：${whitelist.allowedModelsFor(profile.vendor).ifEmpty { listOf("（空）") }.joinToString("、")}",
                fixHint = "带外取得该设备的**整机型号**（如控制台/交付单），把它同时登记到**档案**与**白名单**里。" +
                    "⚠️ 不要用「放宽白名单到任意型号」来绕过——那等于取消 §9.7 的第三维。",
            )
        }
        val admission = whitelist.admit(profile.admissionRequest())
        if (admission is AdmissionDecision.VendorNotAllowed) {
            return ConnectDecision.Refused(
                id = id,
                reason = RefusalReason.VENDOR_NOT_ALLOWED,
                detail = "设备 ${profile.id} 的厂商 ${profile.vendor} 不在白名单内。" +
                    "允许的厂商：${admission.allowedVendors.ifEmpty { listOf("（空）") }.joinToString("、")}",
                fixHint = "确认厂商写法定（大小写不敏感）后，加入白名单。",
            )
        }
        if (admission is AdmissionDecision.ModelNotAllowed) {
            return ConnectDecision.Refused(
                id = id,
                reason = RefusalReason.MODEL_NOT_ALLOWED,
                detail = "设备 ${profile.id} 的型号 ${profile.model} 不在厂商 ${profile.vendor} 的白名单内。" +
                    "该厂商允许的型号：${admission.allowedModels.ifEmpty { listOf("（空）") }.joinToString("、")}",
                fixHint = "要么改档案里的型号，要么经确认后把该型号加进白名单。",
            )
        }
        if (admission !is AdmissionDecision.Admitted && admission !is AdmissionDecision.IpAllowed) {
            // 兜底：白名单新增了变体而这里没接住 —— 宁可拒绝，也不默认放行
            return ConnectDecision.Refused(
                id = id,
                reason = RefusalReason.MODEL_NOT_ALLOWED,
                detail = "准入判定返回了未处理的结果：$admission",
                fixHint = "这是实现缺口（白名单新增了判定变体），请报给 host 维护者。",
            )
        }

        return ConnectDecision.Allowed(profile = profile, credential = credential, hostKey = hostKey)
    }

    /**
     * **终检**：设备回复里读到的厂商/型号（连上之后）。
     *
     * ⚠️ 与 [decide] 的关系：`decide` 用的是**档案登记值**（建连前的闸门），
     *    这里的入参是**设备自报值**。两者都必须是"已知且被允许"。
     *    设备自报值与档案不一致时，[AdmissionDecision] 会把它当成"不在白名单"拒绝——
     *    这正是我们要的：档案与设备说的不一样，就不该继续。
     */
    fun confirmAfterConnect(vendor: String?, model: String?): AdmissionDecision =
        whitelist.admit(AdmissionRequest(host = "0.0.0.0", vendor = vendor, model = model))

    /**
     * 终检（带地址版）：地址走预检，厂商/型号走终检。
     */
    fun confirmAfterConnect(host: String, vendor: String?, model: String?): AdmissionDecision =
        whitelist.admit(AdmissionRequest(host = host, vendor = vendor, model = model))

    private fun resolveCredential(ref: CredentialRef, env: (String) -> String?): DeviceCredential? = when (ref) {
        is CredentialRef.Store -> CredentialStore.get(ref.storeKey)
            // ⚠️ 库里没有时**不再**退回环境变量：两条通路都得逞会让"凭据从哪来"变得不可审计。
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
        fun of(profiles: List<DeviceProfile>, whitelist: DeviceWhitelist): DeviceRegistry {
            val duplicated = profiles.groupingBy { it.id }.eachCount().filterValues { it > 1 }.keys
            require(duplicated.isEmpty()) {
                "设备档案 id 重复：${duplicated.sorted()}。一个 id 只能有一份档案（单一事实来源）。"
            }
            return DeviceRegistry(profiles.associateBy { it.id }, whitelist)
        }
    }
}
