/*
 * NMLite — host
 * 纳管白名单 —— §9.7「按 厂商 + 型号 + IP 段 限定可纳管范围，超出范围拒绝接入」
 *
 * ============================================================================
 * 【为什么这是"真正的凭据防线"之一，而不只是一个校验】
 *
 * §9.2 的凭据"不落配置 / 内存中保存"只能降低**泄漏**的概率，
 * 而不能降低**泄漏后的杀伤半径**——那要靠本文件。
 *
 * 因为白名单是**独立于凭据的一层**：
 *   - 攻击者即使拿到了凭据，也只能打白名单内的设备
 *   - 运维配错凭据（如把测试环境的密码用到生产）也不会越界
 *
 * 这个性质叫"纵深防御"里的一条：**不依赖上游那一层是对的**。
 * §9 把"最小权限账号 / 白名单 / 读写分级 / 审计主体化"并列，
 * 正是因为它们各自失效的方式不同——任何单点都不足以兜住。
 *
 * ============================================================================
 * 【为什么是"厂商 + 型号 + IP 段"三者的合取，而不是三个独立开关】
 *
 * §9.7 原文就是三个条件并列。实现上有一个必须想清楚的问题：
 * **三个条件是 AND 还是 OR？**
 *
 * 答案是 AND（[AdmissionDecision] 逐条给出未满足的项）：
 *   - 若为 OR，则"厂商=华为"这一条会让**任意**华为设备（包括白名单之外网段的）
 *     都能接入 —— 白名单退化为"品牌白名单"，失去意义。
 *   - AND 的代价是配置更繁琐（每类设备都要写全三项），
 *     但白名单的价值恰在于"**明确列举**允许的对象"，繁琐是它的特性不是缺陷。
 *
 * ⚠️ 但要注意 AND 的一个**常见误配陷阱**：厂商/型号来自**设备回复**
 *    （§1.2 的板卡表 / §4 样本），而不是来自配置。也就是说：
 *    厂商与型号只有在**已经连上设备之后**才知道。
 *    于是"拒绝接入"必然发生在**连接建立之后**——
 *    这减弱了白名单的价值（连接已建立，凭据已被使用）。
 *
 *    故本实现提供两级：
 *      - [IpSegment] 的**预检**（[preCheck]）：IP 不在段内 → **不建连**（最强的拒绝）
 *      - 厂商/型号的**终检**（[admit]）：IP 过了但厂商/型号不符 → 断开并拒绝纳管
 *    现实的接入流程必须**先做预检**，否则白名单的第一道价值就没了。
 * ============================================================================
 */
package com.nmlite.host.whitelist

/**
 * IPv4 地址段（CIDR）。
 *
 * ⚠️ 只支持 IPv4。理由：§1.1 的设备接入是 IPv4 的字面 IP（`<NE-IP>`），
 *    本项目没有 IPv6 需求。**不实现 IPv6 是刻意的**——半吊子的 IPv6
 *    支持（如只比字符串前缀）会比"明确不支持"危险得多。
 */
class IpSegment private constructor(
    /** 网络地址（已按前缀长度归一化，如 10.1.0.0）。 */
    val network: Long,
    val prefixLength: Int,
    val source: String,
) {
    /** 掩码。 */
    private val mask: Long = if (prefixLength == 0) 0L else (-1L shl (32 - prefixLength)) and 0xFFFFFFFFL

    /** 判断一个 IPv4 地址是否属于本段。 */
    fun contains(host: String): Boolean {
        val addr = parseIpv4(host) ?: return false
        return (addr and mask) == (network and mask)
    }

    override fun toString(): String = source

    companion object {
        /**
         * 解析 `10.0.0.0/24` 或裸 IP `10.0.0.1`（后者按 /32 处理）。
         *
         * ⚠️ 非法规格返回 null 而非抛异常：白名单来自运维配置，
         *    一条写错的段**不应该**让整个服务起不来——但**必须被报出来**
         *    （[DeviceWhitelist] 会把它收进 [DeviceWhitelist.invalidEntries]，
         *     由启动日志与审计呈现）。静默丢弃才是危险的。
         */
        fun parseOrNull(spec: String): IpSegment? {
            val text = spec.trim()
            if (text.isEmpty()) return null
            val slash = text.indexOf('/')
            val ipPart = if (slash >= 0) text.substring(0, slash) else text
            val prefix = if (slash >= 0) text.substring(slash + 1).toIntOrNull() else 32
            if (prefix == null || prefix < 0 || prefix > 32) return null

            val addr = parseIpv4(ipPart) ?: return null
            val mask = if (prefix == 0) 0L else (-1L shl (32 - prefix)) and 0xFFFFFFFFL
            return IpSegment(addr and mask, prefix, text)
        }

        /** 解析 IPv4 点分十进制 → Long。非法返回 null。 */
        fun parseIpv4(host: String): Long? {
            val parts = host.trim().split('.')
            if (parts.size != 4) return null
            var v = 0L
            for (p in parts) {
                // ⚠️ 拒绝 "01" 这类前导零写法：不同系统对它的解释不一致
                //    （八进制 vs 十进制），是经典的 SSRF/绕过来源。
                //    白名单是最不能容忍"两边解释不同"的地方。
                if (p.isEmpty() || p.length > 3 || (p.length > 1 && p[0] == '0')) return null
                val n = p.toIntOrNull() ?: return null
                if (n < 0 || n > 255) return null
                v = (v shl 8) or n.toLong()
            }
            return v
        }
    }
}

/** 一台设备的接入申请（来自发现流程 / 运维手工添加）。 */
data class AdmissionRequest(
    val host: String,
    /** 厂商，如 `huawei`。来自配置或设备回复；未知时传 null。 */
    val vendor: String? = null,
    /** 型号，如 `TKP1OM256` / `P1OMC`。未知时传 null。 */
    val model: String? = null,
)

/**
 * 纳管决策。
 *
 * ⚠️ 不用 `Boolean` 返回：拒绝时**必须**说明是哪一条不满足。
 *    "拒绝接入"而不知原因，是运维最痛的一类错误——
 *    他会去查网络、查凭据、查防火墙，而真正的原因是白名单少写了一行。
 */
sealed interface AdmissionDecision {

    /** 允许纳管。 */
    data object Admitted : AdmissionDecision

    /**
     * 拒绝：IP 不在任何允许的段内。
     *
     * ⚠️ 这是**最强的拒绝**——调用方应当在**建连之前**就据此返回，
     *    不要先连接再拒绝（见文件头的说明）。
     */
    data class IpNotAllowed(val host: String, val allowedSegments: List<String>) : AdmissionDecision

    /** 拒绝：厂商不在白名单内。此时通常已经连上设备（厂商来自设备回复）。 */
    data class VendorNotAllowed(val vendor: String?, val allowedVendors: Set<String>) : AdmissionDecision

    /** 拒绝：型号不在该厂商的白名单内。 */
    data class ModelNotAllowed(val model: String?, val vendor: String?, val allowedModels: Set<String>) :
        AdmissionDecision

    /** IP 段预检通过（厂商/型号未知，留待终检）。 */
    data object IpAllowed : AdmissionDecision
}

/**
 * 设备纳管白名单（§9.7）。
 *
 * 配置形态（在 §14.3 的 YAML 之外单独一节，因为它是**纳管**策略而非**判据**）：
 *
 * ```yaml
 * admission:
 *   allowed_segments:
 *     - 10.1.0.0/16
 *     - 10.2.3.0/24
 *   vendors:
 *     huawei:
 *       models: [TKP1OM256, TKP1OMC, TKP1CTU, tkp1fanr, tkp1fan, tkp1pah]
 * ```
 */
class DeviceWhitelist private constructor(
    private val segments: List<IpSegment>,
    private val vendorModels: Map<String, Set<String>>,
    /** 解析失败的配置条目原文 —— **必须暴露出来**，见 [IpSegment.parseOrNull] 的说明。 */
    val invalidEntries: List<String>,
) {

    /** 允许的厂商（小写归一化后）。 */
    val allowedVendors: Set<String> get() = vendorModels.keys

    /** 允许的 IP 段（原文，供错误消息与审计用）。 */
    val allowedSegments: List<String> get() = segments.map { it.source }

    /** 某厂商允许的型号集（空集表示未配置该厂商 → 不允许任何型号）。 */
    fun allowedModelsFor(vendor: String): Set<String> =
        vendorModels[vendor.lowercase()] ?: emptySet()

    /**
     * **预检**：只校验 IP 段。用于建连之前。
     *
     * ⚠️ 调用方必须在建连前调用本方法（见文件头的"常见误配陷阱"）。
     */
    fun preCheck(host: String): AdmissionDecision {
        // ⚠️ 空白名单 = 拒绝一切（fail-closed），而不是允许一切。
        //    这是本类最重要的一条默认值：白名单的**误配**必须表现为"连不上"，
        //    而不是"全放行"。若默认放行，一次配置加载失败就等于白名单消失，
        //    而"消失了但没人发现"正是它最坏的工作方式。
        if (segments.isEmpty()) {
            return AdmissionDecision.IpNotAllowed(host, emptyList())
        }
        if (IpSegment.parseIpv4(host) == null) {
            // host 不是字面 IPv4（如域名）：**拒绝**。
            // 理由：域名会在解析时变化，白名单要的是"确定的地址"。
            // 允许域名等于允许 DNS 劫持绕过白名单。
            return AdmissionDecision.IpNotAllowed(host, allowedSegments)
        }
        return if (segments.any { it.contains(host) }) {
            AdmissionDecision.IpAllowed
        } else {
            AdmissionDecision.IpNotAllowed(host, allowedSegments)
        }
    }

    /**
     * **终检**：IP + 厂商 + 型号的**合取**。
     *
     * ⚠️ 三个条件是 AND，理由见文件头。
     */
    fun admit(request: AdmissionRequest): AdmissionDecision {
        val ip = preCheck(request.host)
        if (ip !is AdmissionDecision.IpAllowed) return ip

        // ⚠️ 厂商未知（null）→ 拒绝。不能"未知就放行"：
        //    "未知"在接入流程里最常见的成因是**设备回复没解析出来**，
        //    把它当成放行条件，等于让"解析失败"变成一条绕过白名单的路径。
        val vendor = request.vendor?.lowercase()
        if (vendor == null || vendor !in vendorModels) {
            return AdmissionDecision.VendorNotAllowed(request.vendor, allowedVendors)
        }

        val models = vendorModels.getValue(vendor)
        val model = request.model
        if (model == null || model !in models) {
            return AdmissionDecision.ModelNotAllowed(request.model, request.vendor, models)
        }
        return AdmissionDecision.Admitted
    }

    companion object {
        /**
         * 构造白名单。
         *
         * ⚠️ 不做"非法条目就抛异常"：白名单是**运行时**配置，
         *    一条写错的段不该让整个管理面起不来（那会让一次配置笔误
         *    变成一次全系统故障）。非法条目被收集并在启动日志中警告。
         *    **但**这种宽容必须是有声的——[invalidEntries] 不是给测试看的，
         *    是给启动流程报出来的。
         */
        fun of(
            allowedSegments: List<String>,
            vendors: Map<String, List<String>>,
        ): DeviceWhitelist {
            val parsed = mutableListOf<IpSegment>()
            val invalid = mutableListOf<String>()
            for (s in allowedSegments) {
                val seg = IpSegment.parseOrNull(s)
                if (seg == null) invalid += s else parsed += seg
            }
            val models = vendors.entries.associate { (v, ms) ->
                v.lowercase() to ms.map { it }.toSet()
            }
            return DeviceWhitelist(parsed, models, invalid)
        }

        /**
         * 拒绝一切的白名单（安全默认）。
         *
         * ⚠️ 用途：配置尚未加载完成时的初始状态。
         *    调用方在装配白名单之前若收到接入请求，应当**被拒绝**。
         */
        fun denyAll(): DeviceWhitelist = DeviceWhitelist(emptyList(), emptyMap(), emptyList())
    }
}
