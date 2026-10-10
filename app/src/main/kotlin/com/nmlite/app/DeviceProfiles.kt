/*
 * NMLite — app
 * 设备档案的加载（properties → DeviceProfile）
 *
 * ============================================================================
 * 【键布局由 Lead 定稿（DOC-EXCHANGE R13），本文件按实实现】
 *
 *   devices.PORT1.host=10.1.2.3
 *   devices.PORT1.port=830
 *   devices.PORT1.vendor=Huawei
 *   devices.PORT1.model=TKP1OM256
 *   devices.PORT1.credential.storeKey=port1      # 或 devices.PORT1.credential.env=PORT1
 *   devices.PORT1.hostKey.knownHosts=/etc/nmlite/known_hosts
 *
 * ⚠️ 用**复数** `devices.`：`nmlite.device.hostKey.*` 已经占用了 `device.` 这个词，
 *    单数会有"这两个前缀是一回事吗"的歧义。
 *
 * ============================================================================
 * 【三条语义，弄错任何一条都会把 fail-closed 破掉】
 *
 *  1. **凭据只放引用**（§9.2）：配置里只有"去 CredentialStore 的哪个键取"，
 *     口令本体永远不进配置文件。故这里产出的是 [CredentialRef]，不是口令。
 *
 *  2. **信任锚可逐台覆盖全局**；**两者都没有 ⇒ 档案里 hostKey=null ⇒ 拒绝建连**
 *     （[DeviceRegistry.decide] 的 HOST_KEY_UNCONFIGURED）。刻意**不**在这里补一个
 *     "不校验"的默认值：那等于把 t12 刚修好的中间人缺口从后门打开，
 *     而且没有任何征兆——"配了档案却连不上"才是正确的表现。
 *
 *  3. **vendor/model 缺省 = 未知 ⇒ 拒绝接入**（§9.7 是三维合取）。
 *     §11.2-B4 说整机型号真机从未见过，故"未知"是**当前正常状态**，
 *     表现为连不上是**预期行为**，不是缺陷。
 *
 * ============================================================================
 * 【为什么未知键要直接报错，而不是忽略】
 *   拼错的键不会报错，它只会**静默失效**——"我明明配了却不生效"是运维最难查的形态。
 *   故本解析器对 `devices.<id>.<未知字段>` 直接拒绝，并把允许的字段列出来。
 *   这与 AppConfigLoader 对凭据键的立场一致：配置错误在启动期就该响亮地失败。
 */
package com.nmlite.app

import com.nmlite.host.device.CredentialRef
import com.nmlite.host.device.DeviceProfile
import com.nmlite.southbound.transport.netconf.HostKeyPolicy
import java.nio.file.Path

/** `devices.*` 下的字段名（**唯一事实源**：解析与报错信息都用它）。 */
internal object DeviceProfileFields {
    const val PREFIX: String = "devices."
    const val HOST: String = "host"
    const val PORT: String = "port"
    const val VENDOR: String = "vendor"
    const val MODEL: String = "model"
    const val CREDENTIAL_STORE_KEY: String = "credential.storeKey"
    const val CREDENTIAL_ENV: String = "credential.env"
    const val HOSTKEY_KNOWN_HOSTS: String = "hostKey.knownHosts"
    const val HOSTKEY_FINGERPRINTS: String = "hostKey.fingerprints"
    const val HOSTKEY_TOFU: String = "hostKey.tofu"

    val ALL: List<String> = listOf(
        HOST, PORT, VENDOR, MODEL,
        CREDENTIAL_STORE_KEY, CREDENTIAL_ENV,
        HOSTKEY_KNOWN_HOSTS, HOSTKEY_FINGERPRINTS, HOSTKEY_TOFU,
    )
}

/** 设备档案解析（纯函数：properties 键值 → 档案，可单测）。 */
internal object DeviceProfiles {

    /**
     * 从扁平 properties 里解析出全部设备档案（按 id 排序，便于输出与对照）。
     *
     * @param props 全部配置键值（含非 devices.* 的，本函数只挑出自己那部分）
     * @param globalHostKey 全局信任锚（`nmlite.device.hostKey.*`）。逐台配置优先于它；
     *        两者都没有时档案的 hostKey 为 null（⇒ 建连被拒，见文件头语义 2）。
     */
    fun parse(props: Map<String, String>, globalHostKey: HostKeyConfig): List<DeviceProfile> {
        // 按 id 归组：devices.<id>.<field> → field 可能自带点（credential.storeKey）
        val grouped = LinkedHashMap<String, MutableMap<String, String>>()
        props.forEach { (key, value) ->
            if (!key.startsWith(DeviceProfileFields.PREFIX)) return@forEach
            val rest = key.removePrefix(DeviceProfileFields.PREFIX)
            val dot = rest.indexOf('.')
            if (dot <= 0 || dot == rest.length - 1) {
                throw ConfigException(
                    "设备档案键写法不对：'$key'。" +
                        "正确形态是 devices.<设备id>.<字段>，例如 " +
                        "devices.PORT1.host=10.1.2.3、devices.PORT1.credential.storeKey=port1。",
                )
            }
            val id = rest.substring(0, dot)
            val field = rest.substring(dot + 1)
            grouped.computeIfAbsent(id) { LinkedHashMap() }[field] = value
        }

        val profiles = grouped.map { (id, fields) ->
            build(id, fields, globalHostKey)
        }
        return profiles.sortedBy { it.id }
    }

    private fun build(id: String, fields: Map<String, String>, globalHostKey: HostKeyConfig): DeviceProfile {
        // ---- 未知字段：直接拒绝（拼错的键否则会静默失效）----
        val unknown = fields.keys.filter { it !in DeviceProfileFields.ALL }
        if (unknown.isNotEmpty()) {
            throw ConfigException(
                "设备 $id 的档案里有不认识的键：${unknown.sorted()}。" +
                    "允许的字段：${DeviceProfileFields.ALL.joinToString("、")}。" +
                    "⚠️ 这里刻意不忽略未知键：拼错的键不会报错、只会静默失效，" +
                    "而'我明明配了却不生效'是最难查的一类故障。",
            )
        }

        val host = fields[DeviceProfileFields.HOST]?.trim().orEmpty()
        if (host.isEmpty()) {
            throw ConfigException(
                "设备 $id 的档案缺少 ${DeviceProfileFields.HOST}（设备地址）。" +
                    "⚠️ 必须是字面 IPv4：域名等于允许 DNS 劫持绕过 §9.7 的白名单。",
            )
        }

        val port = fields[DeviceProfileFields.PORT]?.trim()?.let { raw ->
            raw.toIntOrNull() ?: throw ConfigException("设备 $id 的 port 不是整数：'$raw'")
        } ?: DeviceProfile.DEFAULT_PORT
        if (port !in 1..65535) {
            throw ConfigException("设备 $id 的 port 超出范围：$port")
        }

        // ---- 凭据：只放引用，且两种形态**互斥** ----
        val storeKey = fields[DeviceProfileFields.CREDENTIAL_STORE_KEY]?.trim()?.takeIf { it.isNotEmpty() }
        val envHost = fields[DeviceProfileFields.CREDENTIAL_ENV]?.trim()?.takeIf { it.isNotEmpty() }
        if (storeKey != null && envHost != null) {
            throw ConfigException(
                "设备 $id 同时给了 ${DeviceProfileFields.CREDENTIAL_STORE_KEY} 与 " +
                    "${DeviceProfileFields.CREDENTIAL_ENV}。" +
                    "凭据来源必须唯一：两条通路都得逞会让'凭据从哪来'变得不可审计（§9.2）。",
            )
        }
        if (storeKey == null && envHost == null) {
            throw ConfigException(
                "设备 $id 没有凭据引用。请在档案里给出二者之一：" +
                    "${DeviceProfileFields.CREDENTIAL_STORE_KEY}=<凭据库键> 或 " +
                    "${DeviceProfileFields.CREDENTIAL_ENV}=<设备地址>。" +
                    "⚠️ 口令本体**不得**写进配置（§9.2），只经环境变量或凭据库注入。",
            )
        }
        val credential = if (storeKey != null) CredentialRef.Store(storeKey) else CredentialRef.Env(envHost!!)

        // ---- 信任锚：逐台优先，回落到全局；都没有 → null（⇒ 拒绝建连）----
        val deviceHostKey = hostKeyOf(id, fields)
        val hostKey: HostKeyPolicy? = deviceHostKey ?: globalHostKey.policyOrNull()

        return DeviceProfile(
            id = id,
            host = host,
            port = port,
            // vendor/model 缺省即未知（null）。⚠️ 不得用空串凑合：
            // 空串会被白名单当成"不匹配"，但错误信息说不清"是没配还是配错了"。
            vendor = fields[DeviceProfileFields.VENDOR]?.trim()?.takeIf { it.isNotEmpty() },
            model = fields[DeviceProfileFields.MODEL]?.trim()?.takeIf { it.isNotEmpty() },
            credential = credential,
            hostKey = hostKey,
        )
    }

    /** 逐台信任锚。三种载体互斥（同时给两种 = 信任决定含糊）。 */
    private fun hostKeyOf(id: String, fields: Map<String, String>): HostKeyPolicy? {
        val known = fields[DeviceProfileFields.HOSTKEY_KNOWN_HOSTS]?.trim()?.takeIf { it.isNotEmpty() }
        val fps = fields[DeviceProfileFields.HOSTKEY_FINGERPRINTS]?.trim()?.takeIf { it.isNotEmpty() }
            ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        val tofu = fields[DeviceProfileFields.HOSTKEY_TOFU]?.trim()?.takeIf { it.isNotEmpty() }

        val given = listOfNotNull(known, tofu).size + (if (fps.isNotEmpty()) 1 else 0)
        if (given > 1) {
            throw ConfigException(
                "设备 $id 同时给了多种主机密钥信任锚（knownHosts / fingerprints / tofu）。" +
                    "三者互斥：同时给两种等于'信任决定含糊'，而这是安全决策，不能靠实现挑一个。",
            )
        }
        return when {
            known != null -> HostKeyPolicy.KnownHosts(Path.of(known))
            fps.isNotEmpty() -> HostKeyPolicy.Fingerprints(fps.toSet())
            tofu != null -> HostKeyPolicy.TrustOnFirstUse(Path.of(tofu))
            else -> null
        }
    }
}
