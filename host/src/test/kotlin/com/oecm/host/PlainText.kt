/*
 * OECM — host (test)
 * 展示文本契约的**检查器**（本模块的副本）
 *
 * ============================================================================
 * 【契约】面向运维的文本（拒绝说明 `detail`/`fixHint`、令牌与审计告警、配置校验消息、
 * 调度约束消息）是**纯文本**，不得含 markdown 记号（`**`/反引号/链接…）。
 * 权威定义与"为什么"在 engine 的 `DisplayText`。
 *
 * ⚠️ 副本是刻意的：本模块不依赖 engine，而为一个正则加依赖不划算。
 *    app 的 `MarkerWhitelistScanTest` 会断言"各模块副本与 engine 的权威判据**逐字相同**"。
 *
 * ⚠️ 判据刻意**保守**：`SKIPPED_*` / `PORT-*` / `#8` / `- ` 列表项 / 标识符里的 `_` 都**不算**记号。
 * ⚠️ **脱敏掩码 `***` 由 [MASK_PATTERN] 显式排除**：本模块的 `Redactor` 靠它盖住口令与令牌，
 *    改它就是安全事故——故"任何脱敏后的输出"都不许被判成"含记号"（负向对照见守卫用例）。
 * ============================================================================
 */
package com.oecm.host

import org.junit.jupiter.api.Assertions.assertTrue

internal object PlainText {
    /** 与 engine 的 `DisplayText.MARKER_PATTERN` 同定义（由 app 的扫描测试钉住一致性）。 */
    val MARKER_PATTERN: Regex =
        Regex(
            """\*\*""" +
                """|(?<![A-Za-z0-9_*])\*(?![ \t*])[^*\n]{1,80}?(?<![ \t])\*(?!\*)""" +
                """|`""" +
                """|\[[^\]\n]{1,80}\]\([^)\n]{1,200}\)""" +
                """|^[ \t]{0,3}#{1,6}[ \t]""",
            RegexOption.MULTILINE,
        )

    /**
     * 脱敏掩码：连续 3 个以上星号（[Redactor] 的 `***`）。
     *
     * ⚠️ 它**不是**记号，而是**安全功能**：把口令/令牌在日志里盖住。
     *    判据必须显式排除它——否则任何"脱敏后的输出"都会被误报成"含记号"，
     *    而"误报会让人去改**不是记号**的东西"（改掩码就是安全事故）。
     *    （负向对照见 `DisplayTextTest` / host 的 `DisplayTextContractTest`。）
     */
    val MASK_PATTERN: Regex = Regex("""\*{3,}""")

    /** [text] 里出现的记号（空列表 = 干净）。**脱敏掩码不算**。 */
    fun violations(text: String): List<String> {
        val masks = MASK_PATTERN.findAll(text).map { it.range }.toList()
        return MARKER_PATTERN
            .findAll(text)
            .filterNot { m -> masks.any { m.range.first >= it.first && m.range.last <= it.last } }
            .map { it.value }
            .toList()
    }

    /** 断言一段面向运维的文本干净（失败时把**记号所在的上下文**打出来，便于定位）。 */
    fun assertPlain(
        where: String,
        text: String,
    ) {
        val bad = violations(text)
        val context =
            bad.take(3).joinToString(" / ") { marker ->
                val at = text.indexOf(marker)
                text.substring((at - 40).coerceAtLeast(0), (at + 40).coerceAtMost(text.length))
            }
        assertTrue(bad.isEmpty(), "$where：含 markdown 记号（契约=纯文本）⇒ $bad\n上下文：$context")
    }

    /** 逐行断言（横幅是一行行发出去的，逐行报错更好定位）。 */
    fun assertPlainLines(
        where: String,
        lines: List<String>,
    ) {
        lines.forEachIndexed { i, line -> assertPlain("$where 第 ${i + 1} 行", line) }
    }
}
