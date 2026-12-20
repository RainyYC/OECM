/*
 * OECM — southbound / transport / netconf
 * 联调测试：真的走 SSH（MINA 服务端 + `netconf` subsystem + 真实 socket）
 *
 * ⚠️ 【与 NetconfProtocolTest 的分工】
 *    协议行为（framing 边界、message-id、回复判定）在前者用内存管道测；
 *    本文件专门验证**最后一公里**：
 *      - SSH 建连 / 口令认证 / `netconf` subsystem 真的能打开（不是 exec/shell）；
 *      - hello 真的在 wire 上发了 1.1，并且**分块 framing 真的被使用**；
 *      - 客户端**实际发出的字节**（`receivedRpcs`）符合 §4.6 的报文形态约束。
 *
 * ⚠️⚠️ 【"分块路径被走到过"必须显式断言】
 *    只断言"连上了、数据对了"是不够的：若客户端 hello 只通告 1.0，对端会一直用
 *    `]]>]]>`，分块编解码**一行都不会执行**，而测试照样全绿。
 *    故这里断言两件事：设备侧收到的 hello 含 `base:1.1`，且传输层协商结果是 CHUNKED。
 */
package com.oecm.southbound.transport.netconf

import com.oecm.mockdevice.MockDeviceConfig
import com.oecm.mockdevice.startMockDevice
import com.oecm.plugin.Rpc
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NetconfSshTransportMockDeviceTest {
    private val base = NS_NETCONF_BASE

    private val dataXml =
        """<components xmlns="http://openconfig.net/yang/platform">
  <component><name>PORT-1-1-1</name><power>-60.0</power></component>
</components>"""

    /**
     * 本文件测的是 framing / 报文形态，**不是**主机密钥校验（那有专门的文件）。
     *
     * ⚠️ 必须**显式**给出策略：t12 之后默认是严格的 known_hosts（fail-closed），
     *    不加这一行的话这里会全部因为"未登记的主机"而失败——而那是**期望行为**。
     *    这里用逃生口是因为 mock 每次启动都生成新的主机密钥、且它只在回环地址上跑；
     *    即便如此也刻意写明它不安全，避免被当成范例抄到生产代码里。
     */
    private fun transportFor(dev: com.oecm.mockdevice.MockDeviceHandle) =
        NetconfSshTransport(
            NetconfConnectConfig(
                host = dev.host,
                port = dev.port,
                username = dev.username,
                password = dev.password,
                connectTimeoutMillis = TestBudget.WALL_CLOCK_TOLERANCE_MS,
                idleTimeoutMillis = TestBudget.WALL_CLOCK_TOLERANCE_MS,
                // ⚠️ 不安全，仅测试：不校验对端身份（详见 HostKeyVerificationMockDeviceTest）
                hostKeyPolicy = HostKeyPolicy.InsecureAcceptAnyHostKey,
            ),
        )

    // ========================================================================
    // 1. 全链路：SSH → subsystem → hello → 分块 framing → 一次全量 get
    // ========================================================================

    @Test
    fun `一次全量 get 走真实 SSH 取回数据，且分块 framing 真的被使用`() {
        startMockDevice(MockDeviceConfig(port = 0, dataXml = dataXml)).use { dev ->
            val transport = transportFor(dev)
            try {
                runBlocking {
                    val reply = transport.rpc(Rpc(NetconfRpcTemplates.get(), "get-all"))

                    // ★ 真的取回了设备数据
                    assertTrue(reply.xml.contains("PORT-1-1-1"), "应取回 mock 的 dataXml：${reply.xml}")
                    // ★ 成功的 <get> 回复本来就没有 <ok/> —— 传输层必须照样判成功
                    assertFalse(reply.xml.contains("<ok/>"), "前提：get 的成功回复无 <ok/>")
                    assertTrue(reply.elapsedMillis >= 0)

                    // ★ 分块路径确实被走到：客户端通告了 1.1，且协商结果是分块
                    val hello = dev.receivedHellos.single()
                    assertTrue(
                        hello.contains(NetconfFraming.CAP_BASE_11),
                        "客户端 hello 必须通告 base:1.1，否则对端不会切分块：$hello",
                    )
                    assertEquals(
                        NetconfFraming.CHUNKED,
                        transport.framing,
                        "双方都支持 1.1 → 必须走分块 framing（而不是 ]]>]]>）",
                    )

                    // ★ §9.1 审计需要的两个要素都可取到
                    assertNotNull(transport.deviceSessionId, "设备 hello 里应有 session-id")
                    assertEquals(1, transport.lastRpcMessageId)
                }
            } finally {
                transport.close()
            }
        }
    }

    @Test
    fun `message-id 逐次递增，且设备侧看到的与客户端记录一致`() {
        startMockDevice(MockDeviceConfig(port = 0, dataXml = dataXml)).use { dev ->
            val transport = transportFor(dev)
            try {
                runBlocking {
                    transport.rpc(Rpc(NetconfRpcTemplates.get(), "get-1"))
                    transport.rpc(Rpc(NetconfRpcTemplates.get(), "get-2"))
                    transport.rpc(Rpc(NetconfRpcTemplates.get(), "get-3"))

                    assertEquals(3, transport.lastRpcMessageId)
                    assertEquals(
                        listOf(1, 2, 3),
                        dev.receivedRpcs.map { NetconfMessages.extractMessageId(it) },
                        "设备看到的 message-id 必须严格递增",
                    )
                }
            } finally {
                transport.close()
            }
        }
    }

    // ========================================================================
    // 2. 写路径的报文形态（§4.6）：只有 receivedRpcs 能验证"客户端真发的是什么"
    // ========================================================================

    @Test
    fun `edit-config 走 candidate，confirmed-commit 发的是空 confirmed 元素`() {
        startMockDevice(MockDeviceConfig(port = 0, dataXml = dataXml)).use { dev ->
            val transport = transportFor(dev)
            try {
                runBlocking {
                    transport.rpc(Rpc(NetconfRpcTemplates.editConfigCandidate("<links/>"), "edit"))
                    transport.rpc(Rpc(NetconfRpcTemplates.commitConfirmed(120), "commit-confirmed"))

                    // ★ 断言"客户端实际发出的字节"，而不是"客户端收到了什么"
                    val edit = dev.receivedRpcs.first { it.contains("<edit-config") }
                    assertTrue(
                        edit.contains("<target><candidate/></target>"),
                        "§4.6：写路径必须走 candidate，禁止直接写 running：$edit",
                    )
                    assertFalse(edit.contains("<running/>"))

                    val commit = dev.receivedRpcs.first { it.contains("<commit>") }
                    assertTrue(
                        commit.contains("<confirmed/>"),
                        "§4.6 实测：confirmed-commit 必须是**空** <confirmed/>：$commit",
                    )
                    assertFalse(
                        commit.contains("<confirmed>true</confirmed>"),
                        "1.1 风格会被设备拒绝：Invalid empty value length 4",
                    )
                    assertTrue(commit.contains("<confirm-timeout>120</confirm-timeout>"))
                }
            } finally {
                transport.close()
            }
        }
    }

    // ========================================================================
    // 3. 错误路径：设备明确拒绝时必须抛，且把设备原话带给上层
    // ========================================================================

    @Test
    fun `设备拒绝 confirmed-commit 写法时传输层抛异常并带上真机错误串`() {
        startMockDevice(MockDeviceConfig(port = 0, dataXml = dataXml)).use { dev ->
            val transport = transportFor(dev)
            try {
                runBlocking {
                    // 故意用 1.1 风格的写法（真机会回 Invalid empty value length 4）
                    val bad =
                        """<rpc xmlns="$base"><commit><confirmed>true</confirmed></commit></rpc>"""
                    val e =
                        assertThrows(NetconfRpcErrorException::class.java) {
                            runBlocking { transport.rpc(Rpc(bad, "bad-confirmed")) }
                        }
                    assertTrue(
                        e.message!!.contains("Invalid empty value length 4"),
                        "设备原话必须透出（排查完全靠它）：${e.message}",
                    )
                    assertEquals(1, e.messageId, "§9.1：失败的那次 RPC 也要能记进审计")
                }
            } finally {
                transport.close()
            }
        }
    }

    @Test
    fun `设备不支持 XPath 过滤时传输层抛异常而不是当成成功`() {
        startMockDevice(MockDeviceConfig(port = 0, dataXml = dataXml)).use { dev ->
            val transport = transportFor(dev)
            try {
                runBlocking {
                    val xpathRpc = """<rpc xmlns="$base"><get><filter type="xpath">
  <components xmlns="http://openconfig.net/yang/platform"/></filter></get></rpc>"""
                    val e =
                        assertThrows(NetconfRpcErrorException::class.java) {
                            runBlocking { transport.rpc(Rpc(xpathRpc, "get-xpath")) }
                        }
                    assertTrue(
                        e.errors.any { it.errorTag?.contains("not-supported") == true } ||
                            e.message!!.contains("not supported", ignoreCase = true),
                        "应把设备的 rpc-error 原样带出：${e.message}",
                    )
                }
            } finally {
                transport.close()
            }
        }
    }

    // ========================================================================
    // 4. 会话复用与关闭
    // ========================================================================

    @Test
    fun `同一传输实例复用一条 SSH 会话——多次 RPC 不重复建连`() {
        startMockDevice(MockDeviceConfig(port = 0, dataXml = dataXml)).use { dev ->
            val transport = transportFor(dev)
            try {
                runBlocking {
                    repeat(3) { transport.rpc(Rpc(NetconfRpcTemplates.get(), "get")) }
                    assertEquals(1, transport.connectionCount, "§9.6：每设备单会话复用")
                    // 只发过一次 hello（建连时），之后都是复用同一条 subsystem 通道
                    assertEquals(1, dev.receivedHellos.size)
                }
            } finally {
                transport.close()
            }
            // close 之后再发必须明确失败，而不是挂住
            assertThrows(IllegalStateException::class.java) {
                runBlocking { transport.rpc(Rpc(NetconfRpcTemplates.get(), "after-close")) }
            }
        }
    }
}
