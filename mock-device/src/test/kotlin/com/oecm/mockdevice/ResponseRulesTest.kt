package com.oecm.mockdevice

import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * 响应脚本的**形态判定**断言（纯函数，不起服务器）。
 *
 * ⚠️ 本组的存在理由（一个真实缺陷）：
 *    `isFullReply` 原先用字符串前缀判定，只剥 XML 声明、不剥注释。于是 app 的样本文件
 *    （声明 + 十几行文档注释 + `<rpc-reply>`）被判成 data 片段 → 被再包一层 `<data>` →
 *    又因为请求带子树 filter、`<components/>` 与 `<rpc-reply>` 不匹配 → 取回的 data 全空。
 *    失败信息只有"data 下没有子元素"，与真实原因隔了三层。
 *
 * ⚠️ 教训（写进断言思路）：**判定函数要对"合法的其他写法"稳健，而不是对样例稳健**。
 *    故下面逐条覆盖声明/注释/处理指令/前导空白/命名空间前缀/BOM 六类前言写法，
 *    再覆盖"同前缀但不同名"（`<rpc-reply-x>`）这类前缀判定的经典陷阱。
 */
@DisplayName("响应脚本：完整回复判定（按 XML 结构，不按字符串前缀）")
class ResponseRulesTest {
    /** 与 app 的样本同形：`<rpc-reply>` 里是 `<data>`，data 里是 openconfig 的 components。 */
    private val reply =
        """
        <rpc-reply xmlns="urn:ietf:params:xml:ns:netconf:base:1.0" message-id="1">
          <data>
            <components xmlns="http://openconfig.net/yang/platform">
              <component><name>PORT-1-1-1</name></component>
            </components>
          </data>
        </rpc-reply>
        """.trimIndent()

    private val decl = """<?xml version="1.0" encoding="UTF-8"?>"""

    private val docComment =
        """
        <!--
          demo 样本：全量 <get> 的回复（形状与 §4.1 真机样本一致，规模缩小到 3 个组件）

          注释里故意出现 <?xml 与 <rpc-reply> 字样：用字符串判定的实现会被它们带偏。
        -->
        """.trimIndent()

    @Nested
    @DisplayName("必须判为 true：所有合法的前言写法")
    inner class FullReplyForms {
        @Test
        @DisplayName("① 无声明无注释")
        fun `no declaration no comment`() {
            assertTrue(ResponseRules.isFullReply(reply))
        }

        @Test
        @DisplayName("② 有声明无注释")
        fun `declaration without comment`() {
            assertTrue(ResponseRules.isFullReply("$decl\n$reply"))
        }

        @Test
        @DisplayName("③ 有声明有注释 ← 就是漏掉的那种（app 样本的形态）")
        fun `declaration with doc comment`() {
            assertTrue(
                ResponseRules.isFullReply("$decl\n$docComment\n$reply"),
                "带文档注释的完整回复必须仍被判为完整回复；否则会被再包一层 <data>，filter 一上就全空",
            )
        }

        @Test
        @DisplayName("④ 只有注释无声明")
        fun `comment without declaration`() {
            assertTrue(ResponseRules.isFullReply("$docComment\n$reply"))
        }

        @Test
        @DisplayName("⑤ 根元素前有空白/换行（含声明与注释之间的空行）")
        fun `arbitrary leading whitespace`() {
            assertTrue(ResponseRules.isFullReply("\n\n   \t\n$reply"))
            assertTrue(ResponseRules.isFullReply("$decl\n\n$docComment\n\n\n$reply\n"))
        }

        @Test
        @DisplayName("⑥ 声明后有处理指令（xml-stylesheet 一类）")
        fun `processing instruction after declaration`() {
            assertTrue(ResponseRules.isFullReply("$decl\n<?xml-stylesheet type=\"text/xsl\" href=\"x.xsl\"?>\n$reply"))
        }

        @Test
        @DisplayName("⑦ 根元素带命名空间前缀（<nc:rpc-reply> 也是合法写法）")
        fun `prefixed root element`() {
            // 前缀写法下，字符串前缀 "<rpc-reply" 完全匹配不上；按 localName 判定才认得出来。
            val prefixed =
                """<nc:rpc-reply xmlns:nc="urn:ietf:params:xml:ns:netconf:base:1.0" message-id="1">""" +
                    """<nc:data/></nc:rpc-reply>"""
            assertTrue(ResponseRules.isFullReply(prefixed))
        }

        @Test
        @DisplayName("⑧ 前置 UTF-8 BOM（是编码产物，不是文档内容）")
        fun `leading bom`() {
            assertTrue(ResponseRules.isFullReply("\uFEFF$decl\n$docComment\n$reply"))
        }
    }

    @Nested
    @DisplayName("必须判为 false：不是完整回复的形态（且不得抛异常）")
    inner class NotFullReply {
        @Test
        @DisplayName("data 片段 / 裸 <data> / 其它根元素")
        fun `fragments and other roots`() {
            assertFalse(
                ResponseRules.isFullReply(
                    "<components xmlns=\"http://openconfig.net/yang/platform\"><component/></components>",
                ),
            )
            assertFalse(ResponseRules.isFullReply("<data><components/></data>"))
            assertFalse(ResponseRules.isFullReply("<ok/>"))
        }

        @Test
        @DisplayName("⚠️ 同前缀但不同元素名（前缀判定的经典陷阱）")
        fun `same prefix but different element name`() {
            // 这两条正是"字符串前缀"判定会误判为 true 的输入。
            assertFalse(ResponseRules.isFullReply("<rpc-reply-x/>"))
            assertFalse(ResponseRules.isFullReply("<rpc-replyfoo/>"))
        }

        @Test
        @DisplayName("空串 / 纯空白 / 只有注释（没有根元素）")
        fun `no root element at all`() {
            assertFalse(ResponseRules.isFullReply(""))
            assertFalse(ResponseRules.isFullReply("   \n\t "))
            assertFalse(ResponseRules.isFullReply("<!-- 只有注释 -->"))
            assertFalse(ResponseRules.isFullReply("$decl\n$docComment"))
        }

        @Test
        @DisplayName("非法 XML / 非 XML 文本：判 false，且判定函数不得抛异常")
        fun `malformed input returns false without throwing`() {
            val hostile =
                listOf(
                    "<rpc-reply><data>", // 未闭合
                    "<rpc-reply/>trailing", // 根元素后有垃圾
                    "<",
                    "<!--",
                    "<![CDATA[",
                    "<?xml",
                    "</>",
                    "hello",
                    "{}",
                    "\uFEFF",
                    "<rpc-reply><a></b></rpc-reply>", // 标签不配对
                )
            for (input in hostile) {
                assertDoesNotThrow(
                    { ResponseRules.isFullReply(input) },
                    "判定函数在输入 ${input.take(20)} 上抛异常了 —— 判定必须永不抛",
                )
                assertFalse(ResponseRules.isFullReply(input), "非完整回复输入必须判 false：${input.take(20)}")
            }
        }
    }

    @Nested
    @DisplayName("规则匹配仍是有意的文本匹配（那是匹配语言，不是形态判定）")
    inner class RuleMatching {
        // 顺序即优先级：先放裸子串规则，才能验证"按 Map 顺序取首条命中"。
        private val rules = ResponseRules(mapOf("<components" to "<b/>", "tag:get" to "<a/>"))

        @Test
        @DisplayName("tag: 按操作名命中；裸子串按 RPC 原文命中")
        fun `tag and bare substring rules`() {
            assertEquals(
                "tag:get",
                rules.match("<rpc message-id=\"1\"><get/></rpc>", "get", null)?.rule,
                "原文里没有 <components，应落回 tag:get",
            )
            assertEquals(
                "<components",
                rules
                    .match(
                        "<rpc message-id=\"1\"><get><filter><components/></filter></get></rpc>",
                        "get",
                        "<components/>",
                    )?.rule,
                "裸子串规则在列表中更靠前，应先命中",
            )
        }
    }
}
