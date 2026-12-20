/*
 * OECM — app (test)
 * ★★ 静态扫描的**范围**：只认「本仓库 git 跟踪的文件」（t56 查实的缺陷，不要改回去）
 *
 * ============================================================================
 * 【为什么必须只看跟踪清单，而不是"从仓库根走一遍文件系统"】
 *
 * 曾经的做法是 `Files.walk(repoRoot)`。它有三个各自致命的毛病：
 *
 *  ① **不看 gitignore** ⇒ 走进 `.worktrees/<别的分支>`（那是**另一个分支的副本**，
 *     不是本仓库的源）。拿别的分支的代码去判断"本分支的源干净"**在定义上就是错的**；
 *     后果是同一个提交 **CI 绿、本地红** —— 结论取决于**这台机器上恰好有哪些目录**。
 *     实测：主工作区 36 个 worktree ⇒ `MarkerWhitelistScanTest` 一次报出 200+ 条
 *     "未白名单解释的记号"，全部来自 `.worktrees/`。
 *  ② ★ 它给出的是**假警报**，而本仓有明文纪律：**检查工具的假警报会训练人忽略警告**。
 *     一个"因为你有 worktree 所以一直红"的网，会让人习惯性忽略红。
 *  ③ 构建产物 / 变异产物 / 任何本地垃圾同理（`build/`、`mut-XXX`、`.scratch/`…）。
 *
 * 【为什么不用"排除目录清单"（`Files.walk` + 一串 skip）】
 *   那份清单**注定过时**：本仓已经有过 `dist/`、`.probe-run/`、`.bundle-out/`、
 *   `.deploy-simXXX` 这类新目录（见 `.gitignore` 的历史）。漏一个就复发，
 *   而且**漏了不会有任何提示** —— 又是一种"静默失真"。
 *   跟踪清单不是清单，是**事实**：新目录天然不在里面。
 *
 * 【为什么 git 不可用时必须**大声失败**】
 *   不静默退化回 `Files.walk`（等于把这个缺陷悄悄放回来），也不 `skip`
 *   （"扫不到 ⇒ 恒绿"比红更糟）。⇒ 一律 `AssertionError`，并带上怎么修。
 * ============================================================================
 */
package com.oecm.app

import org.junit.jupiter.api.Assertions.assertTrue
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

object TrackedSources {
    /**
     * **本仓库 git 跟踪的**文件（相对仓库根的 POSIX 路径，已排序）。
     *
     * ⚠️ 用 `git ls-files` 而不是 `Files.walk`：见文件头（t56）。
     */
    fun trackedFiles(root: Path): List<String> {
        val proc =
            try {
                ProcessBuilder("git", "-C", root.toString(), "ls-files", "-z")
                    .redirectErrorStream(false)
                    .start()
            } catch (e: IOException) {
                throw AssertionError(
                    "本测试要用 git（`git ls-files` 列出**本仓库跟踪的**源）——在 $root 起不来 git：" +
                        "${e.message}。⚠️ 不要改回 Files.walk：那会把 .worktrees/<别的分支> 一起扫进来（t56）",
                    e,
                )
            }
        // ⚠️ 先把两条流都读完再 waitFor：输出一多就会把管道堵死（父子互等）
        val out = proc.inputStream.readBytes().toString(Charsets.UTF_8)
        val err = proc.errorStream.readBytes().toString(Charsets.UTF_8)
        if (!proc.waitFor(120, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            throw AssertionError("git ls-files 120s 内没结束（仓库根 $root）")
        }
        if (proc.exitValue() != 0) {
            throw AssertionError(
                "git ls-files 失败（exit=${proc.exitValue()}，仓库根 $root）：${err.trim().take(400)}",
            )
        }
        // ⚠️ -z：NUL 分隔，中文/空格/换行路径都不会被拆错
        return out.split('\u0000').filter { it.isNotEmpty() }.sorted()
    }

    /**
     * 在**跟踪清单**里挑出路径含 [pathSegment] 的 `.kt` 文件。
     *
     * ⚠️ 清单本身也要**够大**才算可信：`git` 出了怪毛病（空输出）时，
     *    "什么都没扫到 ⇒ 什么都没问题"会让每条网**假绿**。故这里先自证清单规模。
     */
    fun trackedKtSources(
        root: Path,
        pathSegment: String,
    ): List<Path> {
        val tracked = trackedFiles(root)
        assertTrue(
            tracked.size >= 100,
            "git ls-files 只列出 ${tracked.size} 个文件 —— 跟踪清单不可信（本扫描会因此假绿）",
        )
        return tracked
            .asSequence()
            .filter { it.endsWith(".kt") && it.contains(pathSegment) }
            .map { root.resolve(it) }
            .filter { Files.isRegularFile(it) }
            .toList()
    }

    /**
     * ★ **牙**：这些"应当存在于本仓库跟踪清单里"的路径，逐条核对。
     *
     * 为什么单独一条：把扫描源换成"什么都扫不到"（例如清单空了、路径写错了模块）
     * 会让所有基于它的断言**静静变成恒真**。调用方（白名单 / 消费者登记表）
     * 拿这条断言兜住自己：**扫描源不可信 ⇒ 本网可能在假绿**。
     */
    fun assertAllTracked(
        root: Path,
        claimed: Collection<String>,
        what: String,
    ) {
        val tracked = trackedFiles(root).toSet()
        val missing = claimed.filterNot { it in tracked }
        assertTrue(
            missing.isEmpty(),
            "$what 里登记了**本仓库跟踪清单里没有**的路径：$missing （扫描源不可信 ⇒ 本网可能在假绿）",
        )
    }
}
