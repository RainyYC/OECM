/*
 * OECM — mock-device / `real-field` 场景的数据生成
 *
 * ============================================================================
 * 【这个场景为什么必须"照实测值构造"，而不是随便填几个数】
 *
 * 内网真机只读核查给出的是**集合关系**，而不是几个孤立的数字：
 *
 *   · `links`       = **0**      （当前没有任何交叉）
 *   · `topologies`  = **126**    （126 条 oxc-port 登记）
 *   · 带光口        = **130**    （126 业务 + 4 哨兵/监控）
 *   · ★ **拓扑 126 口与带光 126 口完全重合**：拓扑−带光 = 0；带光−拓扑 = 仅那 4 个哨兵口
 *
 * 这条"重合"是它的**核心特征**，也是 #3 那条判据存在的理由：
 * 交叉与带光是**两个独立事实**，"已布纤、未开通"是常态——
 * 用"不在交叉里 ⇒ 空闲 ⇒ 应当无光"判，会得到 **126 条误报**。
 * 只填几个数就复刻不出这个特征：要复刻的是"**272 个业务口里恰好 126 个已布纤且有光**"。
 *
 * 故本文件**按 §1.3/§1.4 的实测事实生成**整机数据：
 *   · 284 个 `PORT-*`（272 业务 + 4 哨兵/监控 + 4 哨兵光源 + 2 网管 + 2 个 1-11 板监控口）
 *   · 12 个非端口组件（2 OCS + 2 MCU + 5 FAN + 2 PSU + 1 CHASSIS）⇒ 296 = §1.4 的组件总数
 *   · 126 个业务口带光（5.4~7.9 dBm，均匀铺开）+ 126 条与它们**逐一对应**的拓扑登记
 *   · 4 个哨兵/监控口常亮且**不在**拓扑登记里（§4.2 / §1.3）
 *   · ST1-4 激光开（laser-bias 5.3/2.7/7.3/8.1 mA、output 3.5~6.1 dBm、**无 input 叶**）
 *
 * ⚠️ 与真机样本同构、不编造设备上不存在的东西：叶名/命名空间/量纲（0.1dBm）全部照 §4.1/§4.2/§4.4。
 * ⚠️ 哨兵（`sentry-config`）是**照规格 §4.1 编的**，不是真机读数：§八 假定"业务口每口恒有
 *    `dir=in`/`dir=out` 两条、`sentry-state` 与 key 叶同级"，本场景据此逐口写出；真机形态待
 *    `docs/内网验证清单.md` §八 回填（在那之前别把这里的"每口两条"当成实测事实）。
 * ⚠️ 两处**如实标注**的出入（写在这里而不是藏起来）：
 *    ① §1.2 另提到一个 `SOFTWARE_MANAGER` 组件，但 §1.4 说组件总数是 296 = 284 口 + 12。
 *       本场景按 296 构造（不造 SOFTWARE_MANAGER），这条差异列进插件 README 的 [待验]。
 *    ② 那条 0.1dBm 的阈值（134.0 = 13.4 dBm）与真机同形；单位归一化在解析层做（§1.4-6）。
 * ============================================================================
 */
package com.oecm.mockdevice

/** `real-field` 场景的数据构造（纯函数：同一份输入永远得到同一份数据，便于断言）。 */
internal object RealFieldData {
    const val PROVENANCE: String =
        "内网真机只读核查（§1.3/§1.4）：links=0、topologies=126、" +
            "126 个业务口带光 5.4~7.9 dBm（与拓扑登记逐一重合）、4 个哨兵/监控口常亮、ST1-4 激光开"

    // ---------------------------------------------------------------- 事实常量

    /** 业务口总数（§1.3：`PORT-1-1-1..256` + `PORT-1-1-B1..B16` = 272）。 */
    const val BUSINESS_COUNT: Int = 272

    /** **已布纤且有光**的业务口数（= 拓扑登记条数，子集与前缀一致）。 */
    const val PATCHED_COUNT: Int = 126

    /** 带光口的光功率范围（§内网核查：5.4~7.9 dBm）。 */
    const val LIT_MIN_DBM: Double = 5.4
    const val LIT_MAX_DBM: Double = 7.9

    /** 无光哨兵值（§1.1：空闲口实测 -60.0 dBm，是**真实测量值**不是缺失）。 */
    const val NO_LIGHT_DBM: String = "-60.0"

    /** 哨兵/监控口（设计上常亮，**不在**拓扑登记里——§1.3/§4.2）。 */
    val ALWAYS_LIT: List<Pair<String, String>> =
        listOf(
            "PORT-1-1-SR1" to "5.3",
            "PORT-1-1-SR2" to "5.2",
            "PORT-1-1-MONT" to "2.4",
            "PORT-1-1-MONR" to "2.4",
        )

    /** 哨兵光源口（§4.2：有 transceiver/laser-bias-current 与 output-power，**无 input**）。 */
    val SOURCE_PORTS: List<Triple<String, String, String>> =
        listOf(
            Triple("PORT-1-11-ST1", "5.3", "5.8"),
            Triple("PORT-1-11-ST2", "2.7", "4.2"),
            Triple("PORT-1-11-ST3", "7.3", "5.0"),
            Triple("PORT-1-11-ST4", "8.1", "6.1"),
        )

    /** 网管口（§1.3：没有 rx/tx-port-fault，故检查项 10 里它们落 SKIPPED_ROLE）。 */
    val MGMT_PORTS: List<String> = listOf("PORT-1-71-NM", "PORT-1-72-NM")

    /** 1-11 板的 MONT/MONR：**无光数据**（§1.3；配置里由 not_applicable_ports 声明为不适用）。 */
    val NO_LIGHT_DATA_PORTS: List<String> = listOf("PORT-1-11-MONT", "PORT-1-11-MONR")

    /** 12 个非端口组件（§1.2 的板型码 + §4.4 的读数形态）。 */
    private val BOARDS: List<Triple<String, String, String>> =
        listOf(
            Triple("OCS-1-1", "oc-platform-types:OCS", "P1OM256"),
            Triple("OCS-1-11", "oc-platform-types:OCS", "P1OMC"),
            Triple("MCU-1-71", "oc-platform-types:CONTROLLER_CARD", "P1CTU"),
            Triple("MCU-1-72", "oc-platform-types:CONTROLLER_CARD", "P1CTU"),
            Triple("FAN-1-94", "oc-platform-types:FAN", "P1FANR"),
            Triple("FAN-1-95", "oc-platform-types:FAN", "P1FANR"),
            Triple("FAN-1-96", "oc-platform-types:FAN", "P1FANR"),
            Triple("FAN-1-97", "oc-platform-types:FAN", "P1FAN"),
            Triple("FAN-1-98", "oc-platform-types:FAN", "P1FANR"),
            Triple("PSU-1-110", "oc-platform-types:POWER_SUPPLY", "P1PAH"),
            Triple("PSU-1-113", "oc-platform-types:POWER_SUPPLY", "P1PAH"),
            Triple("CHASSIS-1", "oc-platform-types:CHASSIS", "P1DOM"),
        )

    // ---------------------------------------------------------------- 对外

    /** 四个数据根的回复（与真机回复同形，含 `<rpc-reply>` 包裹）。 */
    fun replies(): Map<DataRoot, String> =
        mapOf(
            DataRoot.COMPONENTS to componentsReply(),
            DataRoot.CROSS_LINKS to crossLinksReply(),
            DataRoot.TOPOLOGIES to topologiesReply(),
            DataRoot.ALARMS to alarmsReply(),
        )

    /** 全部业务口名（`PORT-1-1-1..256` + `PORT-1-1-B1..B16`）。 */
    fun businessPorts(): List<String> = (1..256).map { "PORT-1-1-$it" } + (1..16).map { "PORT-1-1-B$it" }

    /** **已布纤且有光**的业务口（= 拓扑登记的那 126 个）。 */
    fun patchedPorts(): List<String> = businessPorts().take(PATCHED_COUNT)

    /** 这个口的光功率（已布纤的取 5.4~7.9 均匀铺开；其余 -60.0）。 */
    fun inputPowerOf(port: String): String {
        val idx = businessPorts().indexOf(port)
        if (idx < 0 || idx >= PATCHED_COUNT) return NO_LIGHT_DBM
        val step = (LIT_MAX_DBM - LIT_MIN_DBM) / (PATCHED_COUNT - 1)
        return "%.1f".format(LIT_MIN_DBM + step * idx)
    }

    // ---------------------------------------------------------------- 生成

    private fun componentsReply(): String =
        buildString {
            append(replyHeader(DataRoot.COMPONENTS))
            append("    <components xmlns=\"http://openconfig.net/yang/platform\">\n")
            BOARDS.forEach { (name, type, description) -> append(board(name, type, description)) }
            businessPorts().forEach { append(businessPort(it, inputPowerOf(it))) }
            ALWAYS_LIT.forEach { (name, dbm) -> append(alwaysLitPort(name, dbm)) }
            SOURCE_PORTS.forEach { (name, mA, outDbm) -> append(sourcePort(name, mA, outDbm)) }
            MGMT_PORTS.forEach { append(mgmtPort(it)) }
            NO_LIGHT_DATA_PORTS.forEach { append(barePort(it)) }
            append("    </components>\n")
            append(replyFooter())
        }

    private fun crossLinksReply(): String =
        buildString {
            // ⚠️ 现场 `links` = 0 是**确定事实**（不是"没取到"）：故返回**空的 links 容器**，
            //    而不是 `<data/>` —— 前者是"设备说没有交叉"，后者会被读成"设备没有该数据"。
            append(replyHeader(DataRoot.CROSS_LINKS))
            append("    <links xmlns=\"urn:huawei:params:xml:ns:yang:dc-oxc-cross\"/>\n")
            append(replyFooter())
        }

    private fun topologiesReply(): String =
        buildString {
            append(replyHeader(DataRoot.TOPOLOGIES))
            append("    <topologies xmlns=\"urn:huawei:params:xml:ns:yang:oxc-topology\">\n")
            patchedPorts().forEach { append(topology(port = it)) }
            append("    </topologies>\n")
            append(replyFooter())
        }

    /** 一条拓扑登记（远端字段**全零** = 远端未填，现场 126 条全是这个形态）。 */
    private fun topology(port: String): String =
        """
      <topology>
        <switch-port>
          <sn-id/>
          <ne-ip>0:0:0:0:0:0:0:0</ne-ip>
          <pod-id>0</pod-id>
          <frame-id>0</frame-id>
          <slot-id>0</slot-id>
          <subcard-id>0</subcard-id>
          <port-id>0</port-id>
        </switch-port>
        <oxc-port>$port</oxc-port>
      </topology>
"""

    private fun alarmsReply(): String =
        buildString {
            append(replyHeader(DataRoot.ALARMS))
            append("    <system xmlns=\"http://openconfig.net/yang/system\">\n      <alarms/>\n    </system>\n")
            append(replyFooter())
        }

    // ---------------------------------------------------------------- 组件块

    private fun board(
        name: String,
        type: String,
        description: String,
    ): String =
        """
      <component>
        <name>$name</name>
        <config><name>$name</name><admin-state>ENABLED</admin-state></config>
        <state>
          <name>$name</name>
          <type xmlns:oc-platform-types="http://openconfig.net/yang/platform-types">$type</type>
          <description>$description</description>
          <oper-status xmlns:oc-platform-types="http://openconfig.net/yang/platform-types">oc-platform-types:ACTIVE</oper-status>
        </state>
      </component>
"""

    /**
     * 业务口（§4.1 的最完整形态）：
     * thresholds + rx/tx-port-fault + sentry-config(in/out) + input/output-power + 衰耗 + link-state。
     *
     * ⚠️ 单位一律**真机原样**（0.1dBm）——归一化在解析层做（§1.4-6）。
     *    这里预除会让"单位归一化"这条实现悄悄失效（测试就测不出来了）。
     * ⚠️ link-state 一律 `LINK_DOWN`：真机 §4.1 的样本正是"**有光但链路 DOWN**"
     *    （"已布纤、未开通"的形态），而本判据不读它（§4.5：端口 link-state 与光功率相互独立）。
     */
    private fun businessPort(
        name: String,
        inputDbm: String,
    ): String =
        """
      <component>
        <name>$name</name>
        <config>
          <name>$name</name>
          <thresholds xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface">
            <threshold-type>POWER_ALM</threshold-type>
            <high-threshold-val>134.0</high-threshold-val>
            <low-threshold-val>0.0</low-threshold-val>
          </thresholds>
        </config>
        <properties>
          <property>
            <name>rx-port-fault</name>
            <config><name>rx-port-fault</name><value>false</value></config>
            <state><name>rx-port-fault</name><value>false</value></state>
          </property>
          <property>
            <name>tx-port-fault</name>
            <config><name>tx-port-fault</name><value>false</value></config>
            <state><name>tx-port-fault</name><value>false</value></state>
          </property>
        </properties>
        <optical-port xmlns="http://openconfig.net/yang/transport-line-common">
          <config>
            <sentry-config xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface"><dir>out</dir><sentry-state>NORMAL</sentry-state></sentry-config>
            <sentry-config xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface"><dir>in</dir><sentry-state>NORMAL</sentry-state></sentry-config>
          </config>
          <state>
            <input-power>
              <instant>$inputDbm</instant>
              <min>$inputDbm</min>
              <max>$inputDbm</max>
              <interval>900000000000</interval>
            </input-power>
            <output-power>
              <instant>$NO_LIGHT_DBM</instant>
              <min>$NO_LIGHT_DBM</min>
              <max>$NO_LIGHT_DBM</max>
              <interval>900000000000</interval>
            </output-power>
            <link-state xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface">LINK_DOWN</link-state>
            <infiber-absolute-atten xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface">60.0</infiber-absolute-atten>
            <infiber-relative-atten xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface">60.0</infiber-relative-atten>
            <outfiber-absolute-atten xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface">60.0</outfiber-absolute-atten>
            <outfiber-relative-atten xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface">60.0</outfiber-relative-atten>
          </state>
        </optical-port>
      </component>
"""

    /**
     * 哨兵接收/监控口：**只有 input-power**，阈值 POWER_ALM 80.0/-20.0（§1.3 的角色表）。
     *
     * ⚠️ 它们**不带** output / properties / sentry-config（§1.3 明确）——
     *    这正是"检查项 4/10 对它们不适用"的设备侧理由（不是数据缺失）。
     */
    private fun alwaysLitPort(
        name: String,
        inputDbm: String,
    ): String =
        """
      <component>
        <name>$name</name>
        <config>
          <name>$name</name>
          <thresholds xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-interface">
            <threshold-type>POWER_ALM</threshold-type>
            <high-threshold-val>80.0</high-threshold-val>
            <low-threshold-val>-20.0</low-threshold-val>
          </thresholds>
        </config>
        <optical-port xmlns="http://openconfig.net/yang/transport-line-common">
          <state>
            <input-power>
              <instant>$inputDbm</instant>
              <min>$inputDbm</min>
              <max>$inputDbm</max>
              <interval>900000000000</interval>
            </input-power>
          </state>
        </optical-port>
      </component>
"""

    /** 哨兵光源口（§4.2）：temperature + transceiver/laser-bias-current + output-power，**无 input**。 */
    private fun sourcePort(
        name: String,
        laserMa: String,
        outputDbm: String,
    ): String =
        """
      <component>
        <name>$name</name>
        <config><name>$name</name></config>
        <state>
          <name>$name</name>
          <temperature>
            <instant>42.5</instant>
            <min>42.5</min>
            <max>42.5</max>
            <interval>900000000000</interval>
          </temperature>
        </state>
        <transceiver xmlns="urn:huawei:params:xml:ns:yang:dc-oxc-transceiver">
          <state>
            <laser-bias-current>
              <instant>$laserMa</instant>
              <min>$laserMa</min>
              <max>$laserMa</max>
              <interval>900000000000</interval>
            </laser-bias-current>
          </state>
        </transceiver>
        <optical-port xmlns="http://openconfig.net/yang/transport-line-common">
          <state>
            <output-power>
              <instant>$outputDbm</instant>
              <min>$outputDbm</min>
              <max>$outputDbm</max>
              <interval>900000000000</interval>
            </output-power>
          </state>
        </optical-port>
      </component>
"""

    /** 网管口：**没有** rx/tx-port-fault property（§1.3 的事实，不是缺数据）。 */
    private fun mgmtPort(name: String): String =
        """
      <component>
        <name>$name</name>
        <config><name>$name</name></config>
        <state><name>$name</name></state>
      </component>
"""

    /** 1-11 板的 MONT/MONR：设备上有这个口，但**没有光数据**（§1.3）。 */
    private fun barePort(name: String): String =
        """
      <component>
        <name>$name</name>
        <config><name>$name</name></config>
        <state><name>$name</name></state>
      </component>
"""

    // ---------------------------------------------------------------- 回复外壳

    private fun replyHeader(root: DataRoot): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
            "<!-- real-field 场景：$root 数据（生成自内网真机核查的实测事实，见 RealFieldData） -->\n" +
            "<rpc-reply xmlns=\"urn:ietf:params:xml:ns:netconf:base:1.0\" message-id=\"1\">\n  <data>\n"

    private fun replyFooter(): String = "  </data>\n</rpc-reply>\n"
}
