/*
 * OECM — southbound-model
 * topologies 数据源（huawei-dc-oxc-topology）：OXC 端口 ↔ 远端 NE 的映射
 *
 * ============================================================================
 * 【为什么需要这个数据源 —— 它是检查项 3 产生 126 条误报的根因】
 *
 * 内网真机只读核查（决定性证据）：
 *   1. `links` = **0**（设备当前无任何交叉）—— 我们的读数准确；
 *   2. `topologies` = **126** 条（`oxc-port` 清单，远端字段全为零值）；
 *   3. 集合比对：实测 `input-power > -60 dBm` 的口共 **130** 个
 *      （126 业务口 + SR1/SR2/MONT/MONR 4 个哨兵/监控收光口，设计上常亮），
 *      其中 **拓扑 126 口与带光 126 口完全重合**（交集 126 / 拓扑−带光 = 0 /
 *      带光−拓扑 = 仅那 4 个哨兵/监控口）；
 *   4. 物理语义：**带光**（光纤已插且远端有光）与 **交叉**（OXC 矩阵内导通）
 *      **互相独立** —— 所以"links=0 却 126 口带光"是**真实成立**的状态，不是矛盾。
 *
 * ⇒ 我们此前只从 `links` 推"空闲"，而现场是**已布纤、未开通**：那 126 条 FAIL 是误报。
 *   数据一直都在（§1.4 line 258 早已写明 running 顶层 4 根含 `topologies`；
 *   §6 line 636 也要求"需要槽位时从 topologies/映射表取"），我们只是没取它。
 *
 * ⚠️ 本层**只建数据源**：不做任何"异常/空闲/已布纤"的判定 —— 判据归检查项
 *    （§15 红线 4：阈值与判据只能在检查项里）。
 * ============================================================================
 */
package com.oecm.southbound.model

/**
 * 一条拓扑登记：**OXC 端口 ↔ 远端交换机端口**的映射（`list topology`，key = `oxc-port`）。
 *
 * @param oxcPort `oxc-port` 叶（list key）。YANG 里它是 leafref 到
 *   `/components/component/name`，且 `must type = 'PORT'`，取值形如 `PORT-1-1-1`。
 *
 *   ⚠️ **当不透明字符串用，不要 parse 出槽位语义**（§6 line 636 / §11 B3）：
 *      端口名的泛化性未知（命名规则可能随型号/固件变化），任何从
 *      `PORT-1-1-1` 拆出"框-槽-子卡-口"的代码都是把当前型号的巧合当契约。
 *      需要槽位信息时，用 [RemoteSwitchPort] 里的 `pod/frame/slot/subcard/port`
 *      （那是设备自己给出的结构化字段），而不是拆名字。
 *
 *   ⚠️ 也**不要**据此判断"这个组件是否存在"：拓扑引用到快照里没有的组件时，
 *      本模型**只如实记录**（它就是那段字符串），是否异常由检查层按配置判定 ——
 *      解析层自行判异常会让"设备少返一个组件"变成整份响应的失败。
 *
 * @param remote 远端交换机端口（`switch-port`）。**`null` = 远端未填**，
 *   判据见 [RemoteSwitchPort.of]；现场 126 条当前全是这个形态。
 */
data class TopologyEntry(
    val oxcPort: String,
    val remote: RemoteSwitchPort? = null,
) {
    /** 该拓扑是否给出了可辨认的远端信息（= [remote] != null，便于检查层读起来直白）。 */
    val hasRemote: Boolean get() = remote != null
}

/**
 * 远端交换机端口（`grouping remote-info`，YANG 里 7 个叶）。
 *
 * ============================================================================
 * ⚠️⚠️ 【本类型存在的唯一理由：把"远端未填"与"远端真的连到 0 号口"分开】
 *
 * 现场形态是**字段存在但值为零/空**（不是字段缺席）：
 *   `ne-ip = 0:0:0:0:0:0:0:0`、`sn-id` 空、`pod/frame/slot/subcard/port` 全 0。
 * 若照单收下这些零值，检查层就会得到"远端 = 0 号框 0 号槽 0 号口"这种
 * **看起来是真实指向、实际毫无信息**的对象；而两者的处置完全相反：
 *   · 远端未填 → 说明这一口"已布纤但未开通"，是现场正常态；
 *   · 远端指向 0 号口 → 若真存在，那是**另一回事**（本层不判，但绝不能由补零造出来）。
 * 故：[TopologyEntry.remote] 在"未填"时是 **`null`**，而不是一个补零对象。
 *
 * 【"未填"的判定规则（唯一依据，见 [RemoteSwitchPort.of]）】
 *   一个字段"无信息" = 空白（对 string）或 `null`（缺席）或 **0**（对整数）；
 *   `ne-ip` 另有一条：**全零地址**（`0:0:0:0:0:0:0:0` / `::` / `0.0.0.0`
 *   这类"任意地址"书写）同样算无信息。
 *   当**全部 7 个字段都无信息** ⇒ 判定为"远端未填"，返回 `null`。
 *
 *   ⚠️ 判据是**合取**（全都没有才算未填），不是析取：只要有一个字段给出
 *      可辨认的值（例如真实的 `ne-ip` 或非零 `port-id`），就认为远端信息存在 ——
 *      哪怕它的 `port-id` 恰好是 0。这样"真的连到 0 号口"（有真实 `ne-ip`）
 *      不会被误判成"未填"，而"全零"也蒙不过去。零/空只是**逐个字段**的
 *      无信息记号，判定必须整条一起看。
 * ============================================================================
 */
data class RemoteSwitchPort(
    /** `sn-id`：远端设备序列号。空白 ⇒ null。 */
    val snId: String? = null,
    /** `ne-ip`：远端 NE 地址。全零地址（任意地址）⇒ null。 */
    val neIp: String? = null,
    /** `pod-id`：YANG mandatory（uint16）。0 ⇒ null（无信息）。 */
    val podId: Int? = null,
    /** `frame-id`：uint16。0 ⇒ null。 */
    val frameId: Int? = null,
    /** `slot-id`：uint16，YANG 默认 "0"（默认值本身就是"未指定"）。0 ⇒ null。 */
    val slotId: Int? = null,
    /** `subcard-id`：uint16。0 ⇒ null。 */
    val subcardId: Int? = null,
    /** `port-id`：YANG mandatory（uint16）。0 ⇒ null（**仅当整条都没有其它信息时才导致 remote=null**）。 */
    val portId: Int? = null,
) {
    /**
     * 该对象是否携带任何可辨认的远端信息。
     *
     * [RemoteSwitchPort.of] 已经保证构造出来的对象要么全是 null、要么至少一项非 null；
     * 本属性用于断言与检查层的可读性判断（等价于 `remote != null`）。
     */
    val hasAnyIdentity: Boolean
        get() =
            snId != null ||
                neIp != null ||
                podId != null ||
                frameId != null ||
                slotId != null ||
                subcardId != null ||
                portId != null

    companion object {
        /**
         * 构造远端信息：**全零/空 ⇒ 返回 `null`（远端未填）**。
         *
         * 参数与 YANG 的 7 个叶一一对应。字符串字段（`sn-id`/`ne-ip`）传**原文**，
         * 整数字段传**已解析的值**（`0` 表示无信息）—— 分工是刻意的：
         *   · 文本→类型的转换与"未识别值记缺失"属**解析层**（它才知道哪些叶缺席）；
         *   · "零值/空串等于无信息"这一条判定**只在这里**，避免调用方各自解释零值
         *     （那是"零值被当真值"最容易被引入的地方）。
         */
        fun of(
            snId: String?,
            neIp: String?,
            podId: Int?,
            frameId: Int?,
            slotId: Int?,
            subcardId: Int?,
            portId: Int?,
        ): RemoteSwitchPort? {
            val remote =
                RemoteSwitchPort(
                    snId = snId.textOrNull(),
                    neIp = neIp.ipOrNull(),
                    podId = podId.zeroOrNull(),
                    frameId = frameId.zeroOrNull(),
                    slotId = slotId.zeroOrNull(),
                    subcardId = subcardId.zeroOrNull(),
                    portId = portId.zeroOrNull(),
                )
            return remote.takeIf { it.hasAnyIdentity }
        }

        /** 空白/缺席 ⇒ null（空串不是"序列号为空"，而是"没填"）。 */
        private fun String?.textOrNull(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

        /**
         * 地址 ⇒ null 的两种情形：空白，或**全零地址**。
         *
         * "全零地址"按**通用规则**判定，而不是列举已知写法：整串只由 `0`、`:`、`.` 组成
         * ⇒ 它就是"任意地址/未指定"（现场实测的 `0:0:0:0:0:0:0:0`、IPv6 的 `::`/`::0`、
         * 展开写的 `0000:0000:…:0000`、IPv4 的 `0.0.0.0` 全部由此一条覆盖）。
         * 这样写的好处：新固件换一种全零写法时不会被漏判成"远端已知"。
         *
         * ⚠️ 只做空白与全零判定，**不**做地址合法性校验：本层不判断
         *    "这个 IP 能不能用"（那是判据），只判断"设备有没有填"。
         */
        private fun String?.ipOrNull(): String? {
            val text = this?.trim().orEmpty()
            if (text.isEmpty()) return null
            if (text.all { it == '0' || it == ':' || it == '.' }) return null
            return text
        }

        /** uint 字段：`0` ⇒ null（YANG 的 `default "0"` 语义就是"未指定"）。 */
        private fun Int?.zeroOrNull(): Int? = this?.takeIf { it != 0 }
    }
}
