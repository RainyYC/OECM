/*
 * OECM — app (test)
 * OXC 组网拓扑导入的解析、校验、去重与丢弃规则
 */
package com.oecm.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class OxcTopologyImportTest {
    private fun ok(body: String): ParsedTopologyImport {
        val r = OxcTopologyImport.parse(body)
        assertInstanceOf(ImportParseResult.Ok::class.java, r, "应解析成功：$r")
        return (r as ImportParseResult.Ok).value
    }

    private fun failed(body: String): ImportParseResult.Failed {
        val r = OxcTopologyImport.parse(body)
        assertInstanceOf(ImportParseResult.Failed::class.java, r, "应解析失败：$r")
        return r as ImportParseResult.Failed
    }

    private fun edge(
        a: String,
        ap: String,
        b: String,
        bp: String,
    ): String = """{"a_node_id":"$a","a_node_port_id":"$ap","b_node_id":"$b","b_node_port_id":"$bp"}"""

    private fun mixedV4(
        version: String = "v4.0.261230",
        fullCrosses: String = """[{"node_id":"192.0.2.10","a_port_id":"1","b_port_id":"99"}]""",
        includeFullCrosses: Boolean = true,
    ): String =
        """
        {
          "version": "$version",
          "request_id": "Send_Alg_Topo",
          "message_type": "IMPORT_FULL_TOPO",
          "topology": {
            "super_pod_id": "NULL",
            "topo_type": "NULL",
            "oxc_nodes": [{"node_id": "192.0.2.10", "port_num": 272}],
            "server_nodes": [{"node_id": "192.0.2.50"}],
            "leaf_nodes": [{"node_id": "192.0.2.21", "group_id": "1", "plane_id": "0", "port_num": 32, "port_id_list": [{"port_id": "400GE1/0/17"}]}],
            "spine_nodes": [{"node_id": "192.0.2.22", "group_id": "2", "plane_id": "0", "port_num": 32, "port_id_list": [{"port_id": "400GE1/0/18"}]}],
            "edges": [
              {"a_node_id": "192.0.2.10", "a_node_port_id": "1", "b_node_id": "192.0.2.21", "b_node_port_id": "400GE1/0/17"},
              {"a_node_id": "192.0.2.22", "a_node_port_id": "400GE1/0/18", "b_node_id": "192.0.2.10", "b_node_port_id": "5"}
            ]${if (includeFullCrosses) ",\n            \"full_oxc_crosses\": $fullCrosses" else ""}
          }
        }
        """.trimIndent()

    @Test
    @DisplayName("T01：v3 样例 16 个有效映射逐口符合，32 条 Leaf–Server 边忽略")
    fun v3SampleMaps16Ports() {
        val expected =
            mapOf(
                "1" to listOf(1, 2, 25, 27),
                "2" to listOf(5, 6, 7, 29),
                "3" to listOf(9, 10, 11, 28),
                "4" to listOf(14, 15, 26, 30),
            )
        val leaves = (1..4).map { """{"node_id":"192.0.2.2$it","group_id":"$it"}""" }.joinToString(",")
        val servers = (1..4).map { """{"node_id":"192.0.2.5$it"}""" }.joinToString(",")
        val edges = ArrayList<String>()
        expected.forEach { (g, ports) ->
            ports.forEachIndexed { idx, port ->
                val sw = "192.0.2.2$g"
                val portName = "400GE1/0/1${7 + idx}"
                // 一半边反向写 A/B，验证双向识别与顺序无关。
                edges +=
                    if (port % 2 == 0) {
                        edge(sw, portName, "192.0.2.10", port.toString())
                    } else {
                        edge("192.0.2.10", port.toString(), sw, portName)
                    }
            }
        }
        // 32 条 Leaf–Server 边（非目标）。
        repeat(4) { li ->
            repeat(8) { si ->
                edges += edge("192.0.2.2${li + 1}", "400GE1/0/2${si + 1}", "192.0.2.5${(si % 4) + 1}", "eth0")
            }
        }
        val body =
            """
            {
              "version":"v3.0.260530","request_id":"req-v3","message_type":"IMPORT_FULL_TOPO",
              "topology":{
                "super_pod_id":"NULL","topo_type":"NULL",
                "oxc_nodes":[{"node_id":"192.0.2.10","port_num":272}],
                "server_nodes":[$servers],
                "leaf_nodes":[$leaves],
                "edges":[${edges.joinToString(",")}]
              }
            }
            """.trimIndent()
        val p = ok(body)
        assertEquals(16, p.attachments.size)
        val byGroup = p.attachments.groupBy { it.groupId }
        expected.forEach { (g, ports) ->
            assertEquals(ports.sorted(), byGroup.getValue(g).map { it.portNo }.sorted(), "group $g 的端口")
        }
        assertEquals(1, p.summary.oxcCount)
        assertEquals(4, p.summary.groupCount)
        assertEquals(16, p.summary.mappedPortCount)
        assertEquals(32, p.summary.ignoredEdgeCount)
        assertEquals(0, p.summary.duplicateEdgeCount)
        // 交换机角色/端口按报文原样保留。
        assertEquals(SwitchKind.LEAF, p.attachments.first().switchKind)
        assertEquals("400GE1/0/17", p.attachments.first { it.portNo == 1 }.switchPortId)
    }

    @Test
    @DisplayName("T02：v4 混合样例映射正确；A/B 对调与字段顺序不改变语义摘要")
    fun v4MixedAndSemanticDigest() {
        val p = ok(mixedV4())
        assertEquals(2, p.attachments.size)
        assertEquals(SwitchKind.SPINE, p.attachments.first { it.portNo == 5 }.switchKind)
        assertEquals("2", p.attachments.first { it.portNo == 5 }.groupId)
        val digest = semanticDigest(p.version, p.oxcs, p.attachments)
        val swappedBody =
            """
            {
              "message_type":"IMPORT_FULL_TOPO","version":"v4.0.261230","request_id":"another-request-id",
              "topology":{
                "edges":[
                  {"b_node_id":"192.0.2.10","b_node_port_id":"5","a_node_id":"192.0.2.22","a_node_port_id":"400GE1/0/18"},
                  {"b_node_id":"192.0.2.10","b_node_port_id":1,"a_node_id":"192.0.2.21","a_node_port_id":"400GE1/0/17"}
                ],
                "spine_nodes":[{"group_id":"2","node_id":"192.0.2.22"}],
                "leaf_nodes":[{"group_id":"1","node_id":"192.0.2.21"}],
                "oxc_nodes":[{"port_num":272,"node_id":"192.0.2.10"}],
                "super_pod_id":"SOMETHING_ELSE",
                "full_oxc_crosses":[]
              }
            }
            """.trimIndent()
        val p2 = ok(swappedBody)
        assertEquals(digest, semanticDigest(p2.version, p2.oxcs, p2.attachments), "仅 A/B 交换/字段顺序/无关字段变化不应改变语义")
        // 相同 request_id 改有效映射 ⇒ 摘要不同。
        val p3 = ok(mixedV4().replace("\"group_id\": \"2\"", "\"group_id\": \"3\""))
        assertFalse(digest == semanticDigest(p3.version, p3.oxcs, p3.attachments))
    }

    @Test
    @DisplayName("T03：full_oxc_crosses 内部业务/结构任意（合法 JSON）均不改变解析结果")
    fun fullCrossesContentsDoNotAffectResult() {
        val base = ok(mixedV4(fullCrosses = """[{"node_id":"192.0.2.10","a_port_id":"1","b_port_id":"99"}]"""))
        val weird = ok(mixedV4(fullCrosses = """{"any":[1,2,true,null,{"deep":["garbage"]}],"port":"1-5"}"""))
        val absent = ok(mixedV4(includeFullCrosses = false))
        val list = listOf(base, weird, absent)
        val first = list.first()
        val digest = semanticDigest(first.version, first.oxcs, first.attachments)
        list.forEach {
            assertEquals(digest, semanticDigest(it.version, it.oxcs, it.attachments))
            assertEquals(first.attachments, it.attachments)
            assertEquals(first.summary, it.summary)
        }
    }

    @Test
    @DisplayName("T04/T05：super_pod_id 不参与分区；无效端口格式与超范围拒绝，257/B1 忽略")
    fun portRules() {
        val a = ok(mixedV4().replace("\"super_pod_id\": \"NULL\"", "\"super_pod_id\": \"POD-X\""))
        val b = ok(mixedV4().replace("\"super_pod_id\": \"NULL\"", "\"super_pod_id\": null"))
        assertEquals(a.attachments, b.attachments)

        // 256 是线路口，257 与 B1 是非线路口（被忽略）。
        fun one(
            portJson: String,
            portNum: Int = 272,
        ): ImportParseResult {
            val body =
                """
                {"version":"v4.0.261230","request_id":"r","message_type":"IMPORT_FULL_TOPO",
                 "topology":{"oxc_nodes":[{"node_id":"192.0.2.10","port_num":$portNum}],
                   "leaf_nodes":[{"node_id":"192.0.2.21","group_id":"1"}],
                   "edges":[{"a_node_id":"192.0.2.10","a_node_port_id":$portJson,"b_node_id":"192.0.2.21","b_node_port_id":"400GE1/0/1"}]}}
                """.trimIndent()
            return OxcTopologyImport.parse(body)
        }
        val p256 = (one("\"256\"") as ImportParseResult.Ok).value
        assertEquals(256, p256.attachments.single().portNo)
        assertEquals(0, p256.summary.ignoredEdgeCount)
        // 只有非线路口映射 ⇒ 无有效映射，拒绝。
        val p257 =
            failed(
                """{"version":"v4.0.261230","request_id":"r","message_type":"IMPORT_FULL_TOPO","topology":{"oxc_nodes":[{"node_id":"192.0.2.10","port_num":272}],"leaf_nodes":[{"node_id":"192.0.2.21","group_id":"1"}],"edges":[{"a_node_id":"192.0.2.10","a_node_port_id":"257","b_node_id":"192.0.2.21","b_node_port_id":"400GE1/0/1"}]}}""",
            )
        assertEquals(422, p257.status)
        assertEquals("no_mapped_ports", p257.code)
        val pb =
            failed(
                """{"version":"v4.0.261230","request_id":"r","message_type":"IMPORT_FULL_TOPO","topology":{"oxc_nodes":[{"node_id":"192.0.2.10","port_num":272}],"leaf_nodes":[{"node_id":"192.0.2.21","group_id":"1"}],"edges":[{"a_node_id":"192.0.2.10","a_node_port_id":"B1","b_node_id":"192.0.2.21","b_node_port_id":"400GE1/0/1"}]}}""",
            )
        assertEquals("no_mapped_ports", pb.code)
        val bad =
            failed(
                """{"version":"v4.0.261230","request_id":"r","message_type":"IMPORT_FULL_TOPO","topology":{"oxc_nodes":[{"node_id":"192.0.2.10","port_num":272}],"leaf_nodes":[{"node_id":"192.0.2.21","group_id":"1"}],"edges":[{"a_node_id":"192.0.2.10","a_node_port_id":"PORT-1-1-1","b_node_id":"192.0.2.21","b_node_port_id":"400GE1/0/1"}]}}""",
            )
        assertEquals(422, bad.status)
        assertEquals("invalid_port", bad.code)
        // 声明的 port_num 小于线路口编号 ⇒ 拒绝。
        val over = one("\"9\"", portNum = 8)
        assertInstanceOf(ImportParseResult.Failed::class.java, over)
        assertEquals("invalid_port", (over as ImportParseResult.Failed).code)
    }

    @Test
    @DisplayName("T06：重复/反向边只算一次；端口冲突、交换机端点冲突、缺失组、坏 JSON 都拒绝")
    fun duplicatesAndConflicts() {
        val dup =
            ok(
                """{"version":"v4.0.261230","request_id":"r","message_type":"IMPORT_FULL_TOPO","topology":{
              "oxc_nodes":[{"node_id":"192.0.2.10","port_num":272}],
              "leaf_nodes":[{"node_id":"192.0.2.21","group_id":"1"}],
              "edges":[
                {"a_node_id":"192.0.2.10","a_node_port_id":"1","b_node_id":"192.0.2.21","b_node_port_id":"400GE1/0/1"},
                {"a_node_id":"192.0.2.21","a_node_port_id":"400GE1/0/1","b_node_id":"192.0.2.10","b_node_port_id":1},
                {"a_node_id":"192.0.2.10","a_node_port_id":1,"b_node_id":"192.0.2.21","b_node_port_id":"400GE1/0/1"}
              ]}}""",
            )
        assertEquals(1, dup.attachments.size)
        assertEquals(2, dup.summary.duplicateEdgeCount)

        val portConflict =
            failed(
                """{"version":"v4.0.261230","request_id":"r","message_type":"IMPORT_FULL_TOPO","topology":{
              "oxc_nodes":[{"node_id":"192.0.2.10","port_num":272}],
              "leaf_nodes":[{"node_id":"192.0.2.21","group_id":"1"},{"node_id":"192.0.2.22","group_id":"2"}],
              "edges":[
                {"a_node_id":"192.0.2.10","a_node_port_id":"1","b_node_id":"192.0.2.21","b_node_port_id":"400GE1/0/1"},
                {"a_node_id":"192.0.2.10","a_node_port_id":"1","b_node_id":"192.0.2.22","b_node_port_id":"400GE1/0/1"}
              ]}}""",
            )
        assertEquals(422, portConflict.status)
        assertEquals("port_mapping_conflict", portConflict.code)
        assertEquals("topology.edges[1]", portConflict.path)

        val switchConflict =
            failed(
                """{"version":"v4.0.261230","request_id":"r","message_type":"IMPORT_FULL_TOPO","topology":{
              "oxc_nodes":[{"node_id":"192.0.2.10","port_num":272},{"node_id":"192.0.2.11","port_num":272}],
              "leaf_nodes":[{"node_id":"192.0.2.21","group_id":"1"}],
              "edges":[
                {"a_node_id":"192.0.2.10","a_node_port_id":"1","b_node_id":"192.0.2.21","b_node_port_id":"400GE1/0/1"},
                {"a_node_id":"192.0.2.11","a_node_port_id":"2","b_node_id":"192.0.2.21","b_node_port_id":"400GE1/0/1"}
              ]}}""",
            )
        assertEquals("port_mapping_conflict", switchConflict.code)

        val missingGroup =
            failed(
                """{"version":"v4.0.261230","request_id":"r","message_type":"IMPORT_FULL_TOPO","topology":{
              "oxc_nodes":[{"node_id":"192.0.2.10","port_num":272}],
              "leaf_nodes":[{"node_id":"192.0.2.21"}],
              "edges":[{"a_node_id":"192.0.2.10","a_node_port_id":"1","b_node_id":"192.0.2.21","b_node_port_id":"400GE1/0/1"}]}}""",
            )
        assertEquals(422, missingGroup.status)
        assertEquals("invalid_reference", missingGroup.code)

        val unknownPeer =
            failed(
                """{"version":"v4.0.261230","request_id":"r","message_type":"IMPORT_FULL_TOPO","topology":{
              "oxc_nodes":[{"node_id":"192.0.2.10","port_num":272}],
              "edges":[{"a_node_id":"192.0.2.10","a_node_port_id":"1","b_node_id":"192.0.2.99","b_node_port_id":"x"}]}}""",
            )
        assertEquals("invalid_reference", unknownPeer.code)

        val noMapped =
            failed(
                """{"version":"v4.0.261230","request_id":"r","message_type":"IMPORT_FULL_TOPO","topology":{
              "oxc_nodes":[{"node_id":"192.0.2.10","port_num":272}],
              "leaf_nodes":[{"node_id":"192.0.2.21","group_id":"1"}],
              "edges":[{"a_node_id":"192.0.2.10","a_node_port_id":"257","b_node_id":"192.0.2.21","b_node_port_id":"400GE1/0/1"}]}}""",
            )
        assertEquals("no_mapped_ports", noMapped.code)

        assertEquals(400, failed("{not json").status)
        assertEquals(400, failed("""{"version":"v4.0.261230","version":"v4.0.261230"}""").status)
        val badVersion = failed(mixedV4(version = "v9.9.9"))
        assertEquals(422, badVersion.status)
        assertEquals("unsupported_version", badVersion.code)
        // full_oxc_crosses 自身语法非法仍然是坏 JSON。
        assertEquals(400, failed(mixedV4(fullCrosses = "[{bad}]")).status)
        // 重复键（即使在跳过区域内）也拒绝。
        assertEquals(400, failed(mixedV4(fullCrosses = """[{"x":1,"x":2}]""")).status)
    }
}
