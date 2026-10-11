/*
 * NMLite — engine / 展示文本的契约
 *
 * ============================================================================
 * 【契约：报告 detail（以及其它给运维看的文本）是**纯文本**，不得含 markdown 记号】
 *
 * 为什么把它定成纯文本，而不是"告诉消费端这是 markdown"：
 *
 *   · 同一份文本有三个消费端 —— CLI（终端）、JSON（第三方集成）、GUI（面板）。
 *     要求每个消费端都自带一个 markdown 渲染器是**把成本推给三个地方**，
 *     而它们的渲染规则一旦不一致，"同一句说明在三个地方长得不一样"就成了常态。
 *   · 终端里 markdown 记号**不是强调，是噪音**：`**不是真机**` 在 CLI 里就是字面输出
 *     （本项目的 CLI 与面板都实际出现过这种输出，见 t39/t40 的记录）。
 *   · 这些文本是**给运维看的说明**（"为什么判这个状态 / 该谁处理"），不是文档。
 *
 * ⚠️ 要强调怎么办 —— **靠结构，不靠记号**：
 *   · 结论强度用**状态**表达（PASS / FAIL / OBSERVED / SKIPPED_* / DATA_MISSING）；
 *   · "该谁处理"用**字段**表达（[InspectionReport.NotRunReason.owner]）；
 *   · "缺什么数据"用 [com.nmlite.southbound.model.CheckResult.expected] / `actual` 表达；
 *   · 段首的 `⚠️` 与中文引号「」是**纯文本字符**，可以继续用（它们不依赖渲染器）。
 *
 * 【本对象做什么、不做什么】
 *   · 做：把"什么是记号"写成**一处定义** + 一个检查器，供各模块的守卫用例使用
 *     （engine / app 直接用它；plugin-checkitem 只依赖 plugin-api，故在它的用例里
 *     有一份**同定义的副本**，并在那里注明了这一点）。
 *   · 不做：运行期**不改写**任何文本。契约靠"产出侧干净 + 守卫"维持；
 *     偷偷改写插件写的 detail 会让"报告里看到的"与"插件说的"不一致——
 *     那正是本项目最防的形态。
 *
 * ⚠️ 记号集合刻意**保守**（"宁可漏判，不可误报"）：误报会让人去改**不是记号**的东西。
 *    · `**`（粗体）、反引号（行内代码）、`[文字](链接)` —— 一律算记号；
 *    · 单个 `*` **只在成对强调形态**（`*文字*`，两侧不贴空白）时算记号：
 *      `SKIPPED_*`、`PORT-*` 这类**领域记号**必须原样保留（删了会改语义）；
 *    · 行首 `#`+空格（标题）算记号；而 `#8` / `#9` 是**检查项编号**，不是标题；
 *    · `- ` 列表项与 `_下划线_` **不算**：CLI 的缩进列表与标识符里的下划线与它们无法区分。
 * ============================================================================
 */
package com.nmlite.engine

import com.nmlite.southbound.model.CheckResult

/** 展示文本（报告 detail 等）的契约与检查器。见文件头的契约说明。 */
object DisplayText {

    /**
     * 记号模式（保守，见文件头）。
     *
     * ① `\*\*` 粗体；
     * ② `*文字*` 成对强调（左侧不能紧跟标识符字符，避免 `SKIPPED_*…*` 这类误判）；
     * ③ 反引号；
     * ④ `[文字](链接)`；
     * ⑤ 行首 `#`+空白（标题）。
     */
    val MARKER_PATTERN: Regex = Regex(
        """\*\*""" +                                   // ① 粗体
            """|(?<![A-Za-z0-9_*])\*(?![ \t*])[^*\n]{1,80}?(?<![ \t])\*(?!\*)""" + // ② 成对强调
            """|`""" +                                 // ③ 行内代码
            """|\[[^\]\n]{1,80}\]\([^)\n]{1,200}\)""" + // ④ 链接
            """|^[ \t]{0,3}#{1,6}[ \t]""",               // ⑤ 标题（配合 MULTILINE）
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
        return MARKER_PATTERN.findAll(text)
            .filterNot { m -> masks.any { m.range.first >= it.first && m.range.last <= it.last } }
            .map { it.value }
            .toList()
    }

    /** [text] 是否干净（不含记号）。 */
    fun isClean(text: String): Boolean = !MARKER_PATTERN.containsMatchIn(text)

    /**
     * 逐条检查 [results] 的**展示字段**（`detail` / `expected` / `actual`）。
     *
     * ⚠️ `subject` 不查：它是**标识符**（端口名/板卡名），不是说明文字。
     *    查了它只会让守卫在"设备名字里恰好有 `*`"时误报，而那不是记号问题。
     *
     * @return `"<字段> <主体>: <记号>"` 形式的清单；空 = 干净。
     */
    fun violationsOf(results: Iterable<CheckResult>): List<String> = results.flatMap { r ->
        listOfNotNull(
            r.detail?.let { "detail" to it },
            r.expected?.let { "expected" to it },
            r.actual?.let { "actual" to it },
        ).flatMap { (field, text) ->
            violations(text).map { "$field ${r.subject}: $it" }
        }
    }
}
