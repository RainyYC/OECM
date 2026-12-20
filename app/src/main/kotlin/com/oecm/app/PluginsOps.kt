/*
 * OECM — app
 * 插件运维命令的执行与渲染（install / unload / reload）
 *
 * ============================================================================
 * 【为什么需要这三条命令（而不是"往目录里丢文件"就行）】
 *
 * 内网在 Windows 上发现：正在运行的插件 jar 被占用，删不掉也覆盖不了
 * （Windows 的 JarFile 打开文件时不带 FILE_SHARE_DELETE）。
 * "加载副本"的改造能根治占用，但**即便根治了**，运维仍然需要一条明确的命令路径：
 * 把 jar 拷进目录属于"触发目录监听"，它没有回执、没有退出码、也不告诉你插件到底起没起来。
 * 而卸载/重载本来就不是"丢文件"能表达的意图。
 *
 * ============================================================================
 * 【为什么不是一个"成功/失败"的打印】
 *
 * [PluginOutcome] 有四个变体，它们的**运维含义完全不同**，对应的下一步动作也不同：
 *
 *   Ok        成功                     → 什么都不用做
 *   Blocked   有活着的依赖方挡着         → 先去卸那个依赖方（本文件会列出它）
 *   Rejected  需要人工干预（坏 jar/id 冲突）→ 去修 jar；等多久都不会自己好
 *   NotFound  id/路径不对               → 改命令行
 *
 * 把它们压成一句"失败"的最坏后果是：运维对着一个"卸载失败"反复重试，
 * 而真正需要做的是"先卸另一个插件"——那正是 §6.2 依赖不变量的可操作形式，
 * 必须打印出来，而不是留在日志里。
 * ============================================================================
 */
package com.oecm.app

import com.oecm.plugin.PluginState
import com.oecm.plugin.loader.Blocked
import com.oecm.plugin.loader.DependentRef
import com.oecm.plugin.loader.NotFound
import com.oecm.plugin.loader.Ok
import com.oecm.plugin.loader.PluginLoader
import com.oecm.plugin.loader.PluginOutcome
import com.oecm.plugin.loader.Rejected
import java.nio.file.Path

/** 一次插件运维操作的结果：给人看的文本 + 给脚本用的退出码。 */
data class PluginOpsReport(
    val action: String,
    val text: String,
    val exitCode: Int,
) {
    val ok: Boolean get() = exitCode == PluginsOps.EXIT_OK
}

/**
 * 插件运维三个动作的执行 + 渲染。
 *
 * ⚠️ 刻意**不新造加载器 API**：只用既有的 `install` / `unload` / `reload`
 *    （§6.3 的卸载时序在 `unload` 内部完成：onStop → 回收受管资源 → onUnload → 关 ClassLoader）。
 *    本类只做两件事：调它、把 [PluginOutcome] 翻译成"运维看得懂的话 + 退出码"。
 */
object PluginsOps {
    /** 成功。 */
    const val EXIT_OK: Int = 0

    /**
     * **操作被拒**（[Blocked] / [Rejected]）。
     *
     * ⚠️ 与"参数错"（2）分开是刻意的：这两类的**下一步动作不同**——
     *    2 要改命令行/配置，4 要改**系统状态**（先卸依赖方 / 去修 jar）。
     *    与"装配失败"（1）也不同：核心是好的，只是这一次操作不被允许。
     *    脚本据此可以区分"重试到条件具备"（4，卸掉依赖方后重试是有意义的）
     *    与"改完再说"（2）。
     */
    const val EXIT_REJECTED: Int = 4

    // ------------------------------------------------------------------ 动作

    /**
     * 装载**并启用**。
     *
     * ⚠️ 为什么要多一步 [PluginLoader.reconcile]：`install` 只把 jar 登记为
     *    **DISCOVERED**（不加载类、不调 onLoad/onStart）——这是加载器刻意的两段式，
     *    真正的"加载 → 依赖校验 → 启动"由 reconcile 推动。
     *    对运维来说"装上了但没跑起来"是最困惑的状态，故本命令把它推到稳态，
     *    并报告**最终**状态；若因缺依赖停在 BLOCKED，也如实报告（退出 4）而不是假报成功。
     */
    fun install(
        loader: PluginLoader,
        jar: Path,
    ): PluginOpsReport {
        val outcome = loader.install(jar)
        if (outcome !is Ok) {
            return render(
                "装载",
                jar.toString(),
                outcome,
                outcome.status,
                loader,
                expect = Expect.STARTED,
            )
        }
        val settled = settle(loader, outcome.status.id)
        return render("装载", jar.toString(), outcome, settled, loader, expect = Expect.STARTED)
    }

    fun unload(
        loader: PluginLoader,
        id: String,
    ): PluginOpsReport {
        val outcome = loader.unload(id)
        val settled = loader.status(id) ?: outcome.status
        // ⚠️ 卸载的**期望终态就是"不在册"**（UNLOADED）——不能套用 install 那条
        //    "必须 STARTED 才算成功"的规则，否则一次成功的卸载会被报成退出 4。
        return render("卸载", id, outcome, settled, loader, expect = Expect.GONE)
    }

    /**
     * 重载：不传 [replacementJar] 时由加载器重读原路径。
     *
     * ⚠️ 这条命令是"Windows 上换插件版本"的正解：先 unload（关 ClassLoader）
     *    再指向新 jar 装载，而不是在进程外用别的手段去覆盖一个被占用的文件。
     */
    fun reload(
        loader: PluginLoader,
        id: String,
        replacementJar: Path? = null,
    ): PluginOpsReport {
        val outcome = loader.reload(id, replacementJar)
        // 同上：重载后同样要把它推到稳态（reload 内部会重新登记，启动仍由 reconcile 推动）
        val settled = if (outcome is Ok) settle(loader, id) else loader.status(id) ?: outcome.status
        return render(
            action = if (replacementJar == null) "重载（重读原路径）" else "重载（换用新 jar）",
            target = id,
            outcome = outcome,
            finalStatus = settled,
            loader = loader,
            expect = Expect.STARTED,
            extra = replacementJar?.toString(),
        )
    }

    /** 把某插件（及其它已具备条件的插件）推到稳态；返回该插件的最终状态。 */
    private fun settle(
        loader: PluginLoader,
        id: String,
    ): com.oecm.plugin.PluginStatus {
        runCatching { loader.reconcile() }
        return loader.status(id) ?: com.oecm.plugin.PluginStatus(id, com.oecm.plugin.PluginState.UNLOADED)
    }

    // ------------------------------------------------------------------ 渲染

    /**
     * 本次操作期望的终态（决定"什么才算成功"）。
     *
     * ⚠️ 公开（而不是 private）是因为 [exitCodeOf] 是公开的、且这是它的语义参数：
     *    卸载的期望终态是"不在册"，装载/重载的期望终态是"已启动"——
     *    同一句"Ok"在两种命令下的含义并不相同。
     */
    enum class Expect { STARTED, GONE }

    private fun render(
        action: String,
        target: String,
        outcome: PluginOutcome,
        finalStatus: com.oecm.plugin.PluginStatus,
        loader: PluginLoader,
        expect: Expect,
        extra: String? = null,
    ): PluginOpsReport {
        val text =
            buildString {
                appendLine("=== 插件$action：$target ===")
                extra?.let { appendLine("新 jar    : $it") }
                when (outcome) {
                    is Ok -> renderOk(finalStatus, expect)
                    is Blocked -> renderBlocked(outcome)
                    is Rejected -> renderRejected(outcome, loader)
                    is NotFound -> renderNotFound(outcome, loader)
                }
                appendLine()
                appendLine(scopeNote(loader, outcome))
            }.trimEnd()
        return PluginOpsReport(action = action, text = text, exitCode = exitCodeOf(outcome, finalStatus, expect))
    }

    /**
     * 退出码映射（唯一一处；help 里写的表与这里必须一致）。
     *
     * ⚠️ 关键一条：`Ok` 但插件**最终没跑起来**（如缺依赖停在 BLOCKED）**不算成功**——
     *    对运维来说"装上了但没启动"不是成功，谎报成功会让他以为一切就绪。
     */
    fun exitCodeOf(
        outcome: PluginOutcome,
        finalStatus: com.oecm.plugin.PluginStatus,
        expect: Expect = Expect.STARTED,
    ): Int =
        when (outcome) {
            is Ok ->
                if (expect == Expect.STARTED &&
                    finalStatus.state != PluginState.STARTED
                ) {
                    EXIT_REJECTED
                } else {
                    EXIT_OK
                }
            // 被拒 = 当前状态下不允许；需要运维换一个动作（先卸依赖方 / 去修 jar）
            is Blocked, is Rejected -> EXIT_REJECTED
            // 找不到 = 参数/输入错（id 打错、jar 路径不存在/不是 jar）
            is NotFound -> AppMain.EXIT_CONFIG_ERROR
        }

    private fun StringBuilder.renderOk(
        finalStatus: com.oecm.plugin.PluginStatus,
        expect: Expect,
    ) {
        if (expect == Expect.GONE) {
            appendLine("结果      : 成功（已卸载）")
            appendLine("插件      : ${finalStatus.id}")
            appendLine("状态      : ${finalStatus.state}")
            append("说明      : 已按 §6.3 时序卸载：onStop → 核心强制回收受管资源 → onUnload → 关 ClassLoader")
            return
        }
        if (finalStatus.state != PluginState.STARTED) {
            // 装载/重载本身成功了，但插件没跑起来（最常见：缺依赖）
            appendLine("结果      : 未启动（装载已登记，但没能进入 STARTED）")
            appendLine("插件      : ${finalStatus.id}")
            appendLine("状态      : ${finalStatus.state}")
            finalStatus.reason?.let { appendLine("原因      : $it") }
            appendLine(
                "说明      : " + (stateHint(finalStatus.state) ?: "按上面的原因处理"),
            )
            append("下一步    : 先满足它的依赖（把提供方装上），然后 plugins reload ${finalStatus.id}")
            return
        }
        appendLine("结果      : 成功")
        appendLine("插件      : ${finalStatus.id}")
        appendLine("状态      : ${finalStatus.state}")
        appendLine("说明      : 装载已登记，并已推到稳态（加载 → 依赖校验 → 启动）")
        append("下一步    : 无需动作")
    }

    private fun StringBuilder.renderBlocked(outcome: Blocked) {
        appendLine("结果      : 操作被拒（Blocked）：在册状态未变，目标插件没有被改动")
        appendLine("原因      : ${outcome.status.reason}")
        val live = outcome.dependents.filter { it.isLiveBlocker }
        val idle = outcome.dependents.filterNot { it.isLiveBlocker }
        if (live.isNotEmpty()) {
            appendLine("阻塞方    :（它们是活着的依赖方，先卸/停它们再重试）")
            live.forEach { appendLine("  · ${describeDependent(it)}") }
        }
        if (idle.isNotEmpty()) {
            // ⚠️ 区分"构成阻塞"与"需要告知"：未启动的声明依赖方并不持有实现，
            //    把它们也算成阻塞会造成死锁（卸载 A 要先卸 B，而 B 正因缺能力 BLOCKED 着）。
            appendLine("仅提示    :（声明了依赖但未启动 ⇒ 不构成阻塞，无需先卸）")
            idle.forEach { appendLine("  · ${describeDependent(it)}") }
        }
        if (live.isEmpty() && idle.isEmpty()) {
            appendLine("阻塞方    :（无依赖方 ⇒ 原因不是依赖，见上面的『原因』）")
        }
        append("下一步    : 先处理上面的阻塞方，再重试本条命令")
    }

    private fun describeDependent(d: DependentRef): String = "${d.pluginId}（状态 ${d.state}，依赖能力 '${d.capability}'）"

    private fun StringBuilder.renderRejected(
        outcome: Rejected,
        loader: PluginLoader,
    ) {
        appendLine("结果      : 操作被拒（Rejected）：需人工干预，不是等一等就会好")
        appendLine("原因      : ${outcome.status.reason}")
        appendLine("插件      : ${outcome.status.id}（状态 ${outcome.status.state}）")
        // 已装载的其它插件不受影响 —— 这一点必须说清，否则运维会以为"装坏了整个系统"
        val others = loader.statuses().filter { it.id != outcome.status.id }
        if (others.isNotEmpty()) {
            appendLine("在册插件  : " + others.joinToString("、") { "${it.id}(${it.state})" } + " —— 状态未变，继续服务")
        }
        append("下一步    : 按上面的原因修 jar 或换 id，再重试")
    }

    private fun StringBuilder.renderNotFound(
        outcome: NotFound,
        loader: PluginLoader,
    ) {
        appendLine("结果      : 没有这个目标：${outcome.rawId}")
        appendLine("原因      : ${outcome.reason}")
        val known = loader.loadedIds()
        appendLine(
            if (known.isEmpty()) {
                "当前在册  :（没有已装载的插件）"
            } else {
                // id 打错是最高频的输入错误；把在册 id 直接列出来，省掉一次 `plugins list`
                "当前在册  : " + known.joinToString("、")
            },
        )
        append("下一步    : 核对 id / 路径后重试")
    }

    /**
     * **作用域声明**：这三条命令作用于**本进程的加载器**。
     *
     * ⚠️⚠️ 这条不是免责声明，而是必须说清的语义（本项目实测踩到）：
     *    `:app:run --args="plugins install X"` 是**一次性进程** —— 装完、报告、退出，
     *    插件状态随之消失；而运维以为"装好了"的那台**正在服务的进程**根本没被打到。
     *    两个进程之间目前没有任何通道（无控制 socket / 无管理 API）。
     *
     *    所以真实的运维路径分两种情况，命令本身无法替运维决定用哪种：
     *      1. **要影响正在运行的服务**：把 jar 放进插件目录（=$pluginsDir），
     *         服务的目录监听会装载它。这也是 Windows 上"换版本"唯一可行的做法：
     *         新的放进一个新文件名（不需要覆盖那个被占用的旧文件）。
     *         卸载同理——等"加载副本"改造落地后，原文件就可删，删了即卸载。
     *      2. **本进程内**（控制台 / 未来接进程内命令通道 / CI 诊断）：本条命令直接生效。
     *
     *    ⇒ 已上报 lead：要让命令对**运行中的服务**生效，需要一个设计决策
     *      （进程内命令通道，或让 install 同时把 jar 落盘到插件目录）。本模块不擅自选。
     */
    private fun scopeNote(
        loader: PluginLoader,
        outcome: PluginOutcome,
    ): String =
        when (outcome) {
            is NotFound -> ""
            else ->
                "作用域    : 本进程的加载器（一次性 CLI 调用结束即消失）。" +
                    "要让运行中的服务生效，请把 jar 放进插件目录 ${loader.pluginsDir}（目录监听会装载它）；" +
                    "或经进程内命令通道执行。"
        }

    /** `plugins list` 里对状态的补充提示（BLOCKED/DISABLED 的处置不同）。 */
    fun stateHint(state: PluginState): String? =
        when (state) {
            PluginState.BLOCKED -> "等依赖（可自愈）"
            PluginState.DISABLED -> "需人工修（spiVersion / 坏 jar / id 冲突）"
            else -> null
        }
}
