/*
 * OECM — southbound / transport / netconf
 * message-id 注入 / hello 解析 / 回复判定 的纯函数单测（不依赖对端）
 *
 * ⚠️ 【本文件钉住的是一条会让检查路径"永远判失败"的实测事实】（§1.4）：
 *    成功的 `<get>` 回复**没有** `<ok/>`，`<ok/>` 只出现在 edit-config 这类操作回复里。
 *    把 `<ok/>` 当成功标志 → 每次全量 get 都被判失败，而失败信息看起来像"设备不支持"。
 *    故「成功的 get 回复（无 ok）必须判成功」是本文件的重点用例。
 *
 * ⚠️ 【变异验证】（见 HANDOFF 变异表）：
 *    - 把 isSuccess 改成"必须含 `<ok/>`" → 「成功 get 回复」与「edit-config ok 回复」两条红；
 *    - 把 message-id 注入改成 DOM 往返 → `<confirmed/>` 形态那条红（空元素被写成成对标签）；
 *    - 把 rpc-error 解析失败静默忽略 → 畸形报文那条红。
 */
package com.oecm.southbound.transport.netconf

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NetconfMessagesTest {
    private val base = NS_NETCONF_BASE

    private fun getReply(
        body: String,
        messageId: Int = 1,
    ): String =
        """<?xml version="1.0" encoding="UTF-8"?>
<rpc-reply xmlns="$base" message-id="$messageId">
$body
</rpc-reply>"""

    // ========================================================================
    // 1. message-id 注入（§8：每个 RPC 递增；§9.1：审计 who 要用它）
    // ========================================================================

    @Test
    fun `报文没有 message-id 时注入一个新属性`() {
        val xml = """<rpc xmlns="$base"><get/></rpc>"""
        val out = NetconfMessages.injectMessageId(xml, 7)
        assertEquals("""<rpc xmlns="$base" message-id="7"><get/></rpc>""", out)
    }

    @Test
    fun `报文已有 message-id 时只替换其值`() {
        val xml = """<rpc message-id="99" xmlns="$base"><get/></rpc>"""
        val out = NetconfMessages.injectMessageId(xml, 7)
        assertEquals(
            """<rpc message-id="7" xmlns="$base"><get/></rpc>""",
            out,
            "除 message-id 的值外必须逐字节保留调用方报文",
        )
    }

    @Test
    fun `注入不得改动报文体——空元素 confirmed 必须保持空元素形态`() {
        // ⚠️ §4.6 实测硬约束：confirmed-commit 必须是**空** `<confirmed/>`。
        //    写成 <confirmed>true</confirmed> 设备会报 Invalid empty value length 4。
        //    若注入实现走 DOM 解析后重新序列化，这一条会红（空元素被展开）。
        val xml = """<rpc xmlns="$base"><commit><confirmed/><confirm-timeout>120</confirm-timeout></commit></rpc>"""
        val out = NetconfMessages.injectMessageId(xml, 3)

        assertTrue(out.contains("<confirmed/>"), "空元素形态必须原样保留：$out")
        assertFalse(out.contains("<confirmed>true</confirmed>"))
        assertFalse(out.contains("<confirmed></confirmed>"), "不得把空元素展开成成对标签")
        assertEquals(
            """<rpc xmlns="$base" message-id="3"><commit><confirmed/><confirm-timeout>120</confirm-timeout></commit></rpc>""",
            out,
        )
    }

    @Test
    fun `XML 声明与注释在根元素之前也能正确定位 rpc`() {
        val xml = """<?xml version="1.0"?>
<!-- 一次全量 get -->
<rpc xmlns="$base"><get/></rpc>"""
        val out = NetconfMessages.injectMessageId(xml, 1)
        assertTrue(out.contains("""<rpc xmlns="$base" message-id="1">"""), out)
        assertTrue(out.startsWith("""<?xml version="1.0"?>"""), "声明必须保留")
    }

    @Test
    fun `自闭合的 rpc 根元素也能注入`() {
        val xml = """<rpc xmlns="$base"/>"""
        assertEquals("""<rpc xmlns="$base" message-id="5"/>""", NetconfMessages.injectMessageId(xml, 5))
    }

    @Test
    fun `rpc 属性里含大于号字符时不得把属性值当标签结束`() {
        // 属性值里的 '>' 是合法的，必须在引号内忽略——否则消息会被切坏。
        val xml = """<rpc xmlns="$base" note="a>b"><get/></rpc>"""
        val out = NetconfMessages.injectMessageId(xml, 2)
        assertTrue(out.endsWith("""<get/></rpc>"""), out)
        assertEquals("""<rpc xmlns="$base" note="a>b" message-id="2"><get/></rpc>""", out)
    }

    @Test
    fun `报文缺少 rpc 根元素时报错而不是猜着插入`() {
        val e =
            assertThrows(NetconfProtocolException::class.java) {
                NetconfMessages.injectMessageId("""<get xmlns="$base"/>""", 1)
            }
        assertTrue(e.message!!.contains("<rpc>"), "错误信息要指出契约：${e.message}")
    }

    @Test
    fun `从回复里取回 message-id`() {
        assertEquals(42, NetconfMessages.extractMessageId(getReply("<ok/>", messageId = 42)))
        assertNull(NetconfMessages.extractMessageId("<rpc-reply/>"))
        assertNull(NetconfMessages.extractMessageId("not xml at all"))
    }

    // ========================================================================
    // 2. hello 解析（session-id 与 capabilities）
    // ========================================================================

    @Test
    fun `hello 解析出 session-id 与能力清单`() {
        val hello = """<hello xmlns="$base">
  <capabilities>
    <capability>urn:ietf:params:netconf:base:1.0</capability>
    <capability>urn:ietf:params:netconf:base:1.1</capability>
    <capability>urn:ietf:params:netconf:capability:candidate:1.0</capability>
    <capability>urn:ietf:params:netconf:capability:confirmed-commit:1.1</capability>
  </capabilities>
  <session-id>12345</session-id>
</hello>"""
        val parsed = NetconfMessages.parseHello(hello)
        assertEquals(12345, parsed.sessionId)
        assertEquals(4, parsed.capabilities.size)
        assertTrue(parsed.supportsCandidate())
        assertTrue(parsed.supportsConfirmedCommit())
        assertTrue(parsed.supportsBase11())
    }

    @Test
    fun `设备未通告 candidate 时 supportsCandidate 为假`() {
        val hello = """<hello xmlns="$base"><capabilities>
  <capability>urn:ietf:params:netconf:base:1.0</capability>
</capabilities><session-id>1</session-id></hello>"""
        assertFalse(NetconfMessages.parseHello(hello).supportsCandidate())
    }

    @Test
    fun `能力元素未带命名空间时按 local name 兜底解析`() {
        val hello = """<hello><capabilities><capability>urn:ietf:params:netconf:base:1.0</capability>
</capabilities><session-id>9</session-id></hello>"""
        val parsed = NetconfMessages.parseHello(hello)
        assertEquals(listOf("urn:ietf:params:netconf:base:1.0"), parsed.capabilities)
    }

    // ========================================================================
    // 3. 回复判定：★ 无 rpc-error 即成功（不是看 <ok/>）
    // ========================================================================

    @Test
    fun `★ 成功的 get 回复没有 ok 元素，也必须判成功`() {
        val reply = getReply("<data><components/></data>")
        assertFalse(reply.contains("<ok/>"), "前提：成功的 get 回复本来就没有 <ok/>")
        assertTrue(
            NetconfMessages.isSuccess(reply),
            "§1.4 实测：成功的 <get> 回复无 <ok/>；把 <ok/> 当成功标志会永远判失败",
        )
    }

    @Test
    fun `操作类回复带 ok 也判成功`() {
        assertTrue(NetconfMessages.isSuccess(getReply("<ok/>")))
    }

    @Test
    fun `带 rpc-error 的回复判失败`() {
        val reply =
            getReply(
                """<rpc-error>
  <error-type>application</error-type>
  <error-tag>operation-failed</error-tag>
  <error-severity>error</error-severity>
  <error-message>The request requires a resource that already is in use</error-message>
</rpc-error>""",
            )
        assertFalse(NetconfMessages.isSuccess(reply))
    }

    @Test
    fun `仅 warning 的 rpc-error 不判失败——RFC6241 的 warning 表示操作成功`() {
        val reply =
            getReply(
                """<rpc-error>
  <error-severity>warning</error-severity>
  <error-message>部分叶片不可读</error-message>
</rpc-error>""",
            )
        assertTrue(NetconfMessages.isSuccess(reply))
    }

    @Test
    fun `rpc-error 的字段被完整取出——排查依赖 error-message 原文`() {
        val reply =
            getReply(
                """<rpc-error>
  <error-type>protocol</error-type>
  <error-tag>invalid-value</error-tag>
  <error-severity>error</error-severity>
  <error-path>/rpc/commit/confirmed</error-path>
  <error-message>Invalid empty value length 4</error-message>
</rpc-error>""",
            )
        val err = NetconfMessages.rpcErrors(reply).single()
        assertEquals("protocol", err.errorType)
        assertEquals("invalid-value", err.errorTag)
        assertEquals("error", err.severity)
        assertEquals("Invalid empty value length 4", err.message)
        assertEquals("/rpc/commit/confirmed", err.errorPath)
        assertFalse(err.isWarning)
    }

    @Test
    fun `requireSuccess 抛异常并带上 message-id 与设备原因`() {
        val reply =
            getReply(
                """<rpc-error><error-tag>operation-failed</error-tag>
<error-severity>error</error-severity><error-message>设备忙</error-message></rpc-error>""",
                messageId = 77,
            )
        val e =
            assertThrows(NetconfRpcErrorException::class.java) {
                NetconfMessages.requireSuccess(reply, messageId = 77)
            }
        assertEquals(77, e.messageId, "§9.1：审计要记 RPC message-id，异常必须带上它")
        assertTrue(e.message!!.contains("设备忙"), "设备给的原因必须原样透出：${e.message}")
    }

    @Test
    fun `requireSuccess 不因 warning 抛异常`() {
        NetconfMessages.requireSuccess(
            getReply("""<rpc-error><error-severity>warning</error-severity></rpc-error>"""),
            messageId = 1,
        )
    }

    @Test
    fun `畸形回复必须报协议错误，不得当成成功`() {
        // ⚠️ 变异判据：把"解析失败"静默吞掉（返回空 rpc-error 列表）→ 本用例红。
        //    否则设备返回乱码会表现为"检查通过"。
        assertThrows(NetconfProtocolException::class.java) {
            NetconfMessages.rpcErrors("<rpc-reply><data>未闭合")
        }
        assertThrows(NetconfProtocolException::class.java) {
            NetconfMessages.rpcErrors("")
        }
    }

    // ========================================================================
    // 4. 报文模板：把 §4.6 的形态约束固化成代码
    // ========================================================================

    @Test
    fun `全量 get 模板就是一次 rpc 加 get，不含任何过滤`() {
        assertEquals("""<rpc xmlns="$base"><get/></rpc>""", NetconfRpcTemplates.get())
    }

    @Test
    fun `subtree 过滤模板带 filter type=subtree`() {
        val rpc = NetconfRpcTemplates.get("<components/>")
        assertTrue(rpc.contains("""<filter type="subtree">"""), rpc)
        assertTrue(rpc.contains("<components/>"))
    }

    @Test
    fun `传 XPath 过滤时报错——设备不支持，不要发出去再收一个费解的 rpc-error`() {
        assertThrows(IllegalArgumentException::class.java) {
            NetconfRpcTemplates.get("""<filter xpath="/components/component"/>""")
        }
    }

    @Test
    fun `★ confirmed-commit 模板是空 confirmed 元素——不得写 true`() {
        val rpc = NetconfRpcTemplates.commitConfirmed(120)
        assertTrue(rpc.contains("<confirmed/>"), "§4.6 实测：必须是空 <confirmed/>：$rpc")
        assertFalse(rpc.contains("<confirmed>true</confirmed>"), "写 true 会报 Invalid empty value length 4")
        assertTrue(rpc.contains("<confirm-timeout>120</confirm-timeout>"))
    }

    @Test
    fun `edit-config 模板写 candidate 而不是 running`() {
        val rpc = NetconfRpcTemplates.editConfigCandidate("<links/>")
        assertTrue(rpc.contains("<target><candidate/></target>"), "§4.6：禁止直接写 running：$rpc")
        assertFalse(rpc.contains("<running/>"))
    }

    @Test
    fun `确认提交模板不带 confirmed 元素`() {
        assertEquals("""<rpc xmlns="$base"><commit/></rpc>""", NetconfRpcTemplates.commitConfirming())
    }
}
