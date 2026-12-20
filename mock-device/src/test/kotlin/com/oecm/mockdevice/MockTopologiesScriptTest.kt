/*
 * OECM — mock-device (test)
 * 第 4 个数据源 topologies 的脚本能力（响应脚本 + 数据存储两条路径）
 *
 * ============================================================================
 * 【为什么 mock 侧也要专门钉一下】
 *
 * topologies 是**新加的取数步骤**（第 4 次 RPC）。mock 必须能提供它，
 * 否则"真实巡检链路"的联调与 demo 都只能在真机上做 —— 而那正是我们刚刚
 * 因为"少取了一个根"而吃了 126 条误报的地方。
 *
 * 本文件断言两条路径都能给出 topologies（**不启动 SSH**，直接在协议层驱动，
 * 与 MockDeviceProtocolTest 同一口径；真实 SSH 链路已在 engine 的取数测试里覆盖）：
 *   ① 数据存储（`dataXml`）+ 子树过滤：filter 是 oxc-topology 命名空间的根，
 *      必须只返回这棵子树（不串台到 components/links/system）；
 *   ② 响应脚本（`responses` 的 `filter:<text>` 规则）：原样给出脚本内容，
 *      包括现场形态「字段存在但全零/空」。
 * ============================================================================
 */
package com.oecm.mockdevice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.w3c.dom.Element

class MockTopologiesScriptTest {
    private val base = "urn:ietf:params:xml:ns:netconf:base:1.0"
    private val topoNs = "urn:huawei:params:xml:ns:yang:oxc-topology"

    /** 现场形态（缩小规模）：远端字段**存在但全为零值/空串**。 */
    private val topologyData =
        """
        <components xmlns="http://openconfig.net/yang/platform">
          <component><name>PORT-1-1-1</name></component>
        </components>
        <links xmlns="urn:huawei:params:xml:ns:yang:oxc-cross"/>
        <topologies xmlns="$topoNs">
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
            <oxc-port>PORT-1-1-1</oxc-port>
          </topology>
        </topologies>
        <system xmlns="http://openconfig.net/yang/system"><alarms/></system>
        """.trimIndent()

    private fun protocol(
        responses: Map<String, String> = emptyMap(),
        dataXml: String? = topologyData,
    ) = MockDeviceProtocol(
        MockDeviceConfig(responses = responses, dataXml = dataXml),
        7,
        object : RollbackScheduler {
            override fun schedule(
                timeoutSeconds: Long,
                action: () -> Unit,
            ): () -> Unit = { }
        },
    )

    private fun get(filter: String): String =
        """<rpc xmlns="$base" message-id="102"><get><filter type="subtree">$filter</filter></get></rpc>"""

    private fun dataOf(reply: String): Element {
        val root = NetconfXml.parse(reply).documentElement
        assertEquals("rpc-reply", NetconfXml.name(root), "回复根必须是 rpc-reply：$reply")
        return NetconfXml.firstChild(root, "data") ?: error("回复里没有 <data>：$reply")
    }

    // ========================================================================
    // 一、数据存储 + 子树过滤
    // ========================================================================

    @Test
    @DisplayName("★ 数据存储路径：topologies 的子树过滤只返回这棵子树（不串台到其它三个根）")
    fun `data store serves topologies subtree`() {
        val reply = protocol().handleRpc(get("""<topologies xmlns="$topoNs"/>""")).reply

        val data = dataOf(reply)
        assertTrue(
            reply.contains("<oxc-port>PORT-1-1-1</oxc-port>"),
            "必须能取到拓扑条目：$reply",
        )
        assertTrue(reply.contains("<ne-ip>0:0:0:0:0:0:0:0</ne-ip>"), "远端零值形态要原样给出：$reply")
        // ⚠️ 串台检查：另外三个根的内容不得出现在这次回复里（否则"取到的是别的东西"这类错误不会报错）
        assertFalse(reply.contains("<component>"), "topologies 的过滤不得带回组件：$reply")
        assertFalse(reply.contains("<alarms"), "topologies 的过滤不得带回告警：$reply")
        assertFalse(reply.contains("<links"), "topologies 的过滤不得带回交叉：$reply")
        assertTrue(NetconfXml.childrenNamed(data, "topologies").isNotEmpty(), "data 下应有 topologies")
    }

    @Test
    @DisplayName("★ 空响应形态：数据存储里没有 topologies 时返回 <data/>（不是错误，取数层负责判'取不到'）")
    fun `absent topologies yields empty data`() {
        val reply =
            protocol(dataXml = """<components xmlns="http://openconfig.net/yang/platform"/>""")
                .handleRpc(get("""<topologies xmlns="$topoNs"/>"""))
                .reply

        val data = dataOf(reply)
        assertTrue(NetconfXml.childrenNamed(data, "topologies").isEmpty())
        assertFalse(reply.contains("rpc-error"), "设备确实没有拓扑不是协议错误：$reply")
    }

    // ========================================================================
    // 二、响应脚本路径（`filter:<text>` 规则）
    // ========================================================================

    @Test
    @DisplayName("★ 响应脚本路径：filter 规则命中并原样给出脚本内容（含 <sn-id/> 空元素形态）")
    fun `response script serves topologies`() {
        val scripted = """<topologies xmlns="$topoNs">
  <topology>
    <switch-port><sn-id/><ne-ip>0:0:0:0:0:0:0:0</ne-ip><pod-id>0</pod-id><frame-id>0</frame-id><slot-id>0</slot-id><subcard-id>0</subcard-id><port-id>0</port-id></switch-port>
    <oxc-port>PORT-1-1-9</oxc-port>
  </topology>
</topologies>"""
        val reply =
            protocol(responses = mapOf("filter:<topologies/>" to scripted))
                .handleRpc(get("""<topologies xmlns="$topoNs"/>"""))
                .reply

        assertTrue(reply.contains("PORT-1-1-9"), "脚本内容必须被发出：$reply")
        assertTrue(
            reply.contains("<sn-id/>") || reply.contains("<sn-id></sn-id>"),
            "⚠️ 空元素形态必须保留：现场 sn-id 就是空值，而'字段在但值为空'与'字段缺席'" +
                "在诊断上必须分得开（模型层两者都判'无信息'，但 missingPaths 只记后者）：$reply",
        )
        assertFalse(reply.contains("PORT-1-1-1</oxc-port>"), "脚本命中时不应再回数据存储里的内容：$reply")
    }

    @Test
    @DisplayName("脚本规则按 filter 子串匹配：oxc-topology 命名空间的 filter 能被单独命中")
    fun `filter rule matches the topology namespace only`() {
        val responses =
            mapOf(
                "filter:<components/>" to """<components xmlns="http://openconfig.net/yang/platform"/>""",
                "filter:<topologies/>" to
                    """<topologies xmlns="$topoNs"><topology><oxc-port>PORT-1-1-7</oxc-port></topology></topologies>""",
            )
        val p = protocol(responses = responses, dataXml = null)

        // dataXml = null 时能拿到内容，说明命中的是脚本规则而不是数据存储
        assertTrue(
            p
                .handleRpc(
                    get("""<components xmlns="http://openconfig.net/yang/platform"/>"""),
                ).reply
                .contains("<components"),
        )
        assertTrue(p.handleRpc(get("""<topologies xmlns="$topoNs"/>""")).reply.contains("PORT-1-1-7"))
    }
}
