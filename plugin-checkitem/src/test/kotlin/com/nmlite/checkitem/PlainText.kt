/*
 * NMLite — plugin-checkitem (test)
 * 展示文本契约的**检查器**（本模块的副本）
 *
 * ============================================================================
 * 【契约】报告 `detail`（以及 `expected` / `actual`）是**纯文本**，不得含 markdown 记号。
 * 权威定义在 engine 的 `DisplayText`（那里写了"为什么不用 markdown"以及
 * "要强调怎么办"）。**这里为什么要有一份副本**：本模块按 §6.2 只依赖 `plugin-api`
 * （它就是"外部插件"的形态），**不得**为了测试而依赖 engine。故这份副本是刻意的，
 * 且两边的**样例表**一致（`DisplayTextContractTest` 里逐条对照），避免悄悄分叉。
 *
 * ⚠️ 记号集合刻意保守：`SKIPPED_*` / `PORT-*` / `#8` / `- ` 列表项 / 标识符里的 `_`
 *    **都不是**记号（删了会改语义或误报），详见 engine 的 `DisplayText`。。
 * ============================================================================
 */
package com.nmlite.checkitem

import com.nmlite.southbound.model.CheckResult
import org.junit.jupiter.api.Assertions.assertTrue

internal object PlainText {

    /** 与 engine 的 `DisplayText.MARKER_PATTERN` **同定义**（见文件头）。 */
    val MARKER_PATTERN: Regex = Regex(
        """\*\*""" +
            """|(?<![A-Za-z0-9_*])\*(?![ \t*])[^*\n]{1,80}?(?<![ \t])\*(?!\*)""" +
            """|`""" +
            """|\[[^\]\n]{1,80}\]\([^)\n]{1,200}\)""" +
            """|^[ \t]{0,3}#{1,6}[ \t]""",
        RegexOption.MULTILINE,
    )

    fun violations(text: String): List<String> = MARKER_PATTERN.findAll(text).map { it.value }.toList()

    /** 逐条检查结果里的展示字段（subject 是标识符，不查——见 engine 版的说明）。 */
    fun violationsOf(results: Iterable<CheckResult>): List<String> = results.flatMap { r ->
        listOfNotNull(
            r.detail?.let { "detail" to it },
            r.expected?.let { "expected" to it },
            r.actual?.let { "actual" to it },
        ).flatMap { (field, text) -> violations(text).map { "$field ${r.subject}: $it" } }
    }

    /**
     * 断言这批结果里的展示文本干净。
     *
     * ⚠️ 这条断言被挂在**每个既有用例**上（`runItem` / `Fx.runCheck` / `runPortUsage` 的收尾），
     *    故它不需要为每个检查项另写一遍配置——新写的 detail 一旦带记号，当场红。
     */
    fun assertPlain(results: Iterable<CheckResult>, where: String) {
        val bad = violationsOf(results)
        assertTrue(bad.isEmpty(), "$where：展示文本含 markdown 记号（契约=纯文本）：$bad")
    }

    /** 断言一段给人看的字符串干净（配置校验消息、报告行等）。 */
    fun assertPlainText(text: String, where: String) {
        val bad = violations(text)
        assertTrue(bad.isEmpty(), "$where：展示文本含 markdown 记号（契约=纯文本）：$bad")
    }
}
