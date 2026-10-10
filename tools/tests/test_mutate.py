#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
mutate_test.py —— 变异驱动**自身**的测试

============================================================================
【为什么在临时 git 仓库里测，而不是在 NMLite 仓库里测】
    这个工具会跑 `git checkout --`。拿它去测它自己，就是在用"会丢工作"的
    工具去动真仓库——一旦某条用例写错，赔的是别人的未提交代码。
    故每条用例都 `git init` 到一个**独立的临时目录**：那里的"丢工作"没有任何代价，
    也正是唯一能安全做"工作区脏"这类负向用例的地方。

【为什么不用 Gradle】
    被测的是**驱动的行为**（拒绝/编译门/清旧结果/还原/日志），
    与"跑的是哪个测试框架"无关。故用几个 shim 脚本冒充测试与编译命令：
    用例因此是**秒级、确定性**的，不依赖离线依赖是否齐、不依赖 JVM。
    ⚠️ 但也刻意保留一条"默认路径"用例（见 `默认命令形态`）：它用假的 `gradlew`
       验证真实默认行为（`--rerun-tasks`、编译任务推导），否则默认路径永远没被测过。

【运行】
    python3 -m unittest discover -s tools/tests -v
============================================================================
"""

from __future__ import annotations

import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

TOOL = Path(__file__).resolve().parent.parent / "mutate.py"

RED = "#!/bin/sh\nexit 1\n"
GREEN = "#!/bin/sh\nexit 0\n"
BAD_COMPILE = "#!/bin/sh\necho 'e: 语法错误（模拟编译失败）' >&2\nexit 1\n"


class TempRepo:
    """一个隔离的临时 git 仓库（用例的全部副作用都落在这里，用完即删）。"""

    def __init__(self) -> None:
        self.dir = Path(tempfile.mkdtemp(prefix="nmlite-mutate-test-"))
        self._git("init", "-q", ".")
        self._git("config", "user.email", "t@example.invalid")
        self._git("config", "user.name", "test")
        self.write("src.py", "def f():\n    return 1\n")
        self.write("red.sh", RED, exec=True)
        self.write("green.sh", GREEN, exec=True)
        self.write("badcompile.sh", BAD_COMPILE, exec=True)
        self._git("add", "-A")
        self._git("commit", "-qm", "init")

    # ---- 基础操作 ----
    def _git(self, *args: str) -> str:
        p = subprocess.run(["git", "-C", str(self.dir), *args],
                           capture_output=True, text=True)
        assert p.returncode == 0, f"git {args} 失败：{p.stderr}"
        return p.stdout

    def write(self, rel: str, text: str, exec: bool = False) -> Path:
        f = self.dir / rel
        f.parent.mkdir(parents=True, exist_ok=True)
        f.write_text(text, encoding="utf-8")
        if exec:
            f.chmod(0o755)
        return f

    def read(self, rel: str) -> str:
        return (self.dir / rel).read_text(encoding="utf-8")

    def porcelain(self) -> list[str]:
        return [l for l in self._git("status", "--porcelain").splitlines() if l.strip()]

    def log_lines(self) -> list[dict]:
        f = self.dir / ".git" / "mutate-log.jsonl"
        if not f.is_file():
            return []
        return [json.loads(l) for l in f.read_text(encoding="utf-8").splitlines() if l.strip()]

    # ---- 跑工具 ----
    def run(self, *args: str, expect: int | None = None) -> subprocess.CompletedProcess:
        p = subprocess.run(
            [sys.executable, str(TOOL), "--repo", str(self.dir), *args],
            capture_output=True, text=True,
        )
        if expect is not None:
            assert p.returncode == expect, (
                f"期望退出码 {expect}，实际 {p.returncode}\n--- stdout ---\n{p.stdout}\n--- stderr ---\n{p.stderr}"
            )
        return p

    def cleanup(self) -> None:
        shutil.rmtree(self.dir, ignore_errors=True)


class MutateTestBase(unittest.TestCase):
    def setUp(self) -> None:
        self.repo = TempRepo()

    def tearDown(self) -> None:
        self.repo.cleanup()

    def mutate(self, *extra: str, expect: int | None = None) -> subprocess.CompletedProcess:
        """一次最小变异：把 `return 1` 改成 `return 2`。"""
        return self.repo.run(
            "run", "--name", "T", "--file", "src.py",
            "--replace", "return 1", "--with", "return 2",
            "--test-cmd", "./red.sh", "--compile-cmd", "./green.sh",
            *extra, expect=expect,
        )


# ===========================================================================
# ① 工作区脏 ⇒ 拒绝运行（本工具存在的首要理由）
# ===========================================================================

class RefusesDirtyWorkspace(MutateTestBase):

    def test_脏工作区拒绝运行且不动任何文件(self) -> None:
        before_src = self.repo.read("src.py")
        self.repo.write("src.py", before_src + "# 一处未提交的改动\n")
        dirty_before = self.repo.porcelain()
        self.assertEqual([" M src.py"], dirty_before, "前置条件：工作区应当是脏的")

        p = self.mutate(expect=2)

        self.assertIn("先提交再变异", p.stderr, "拒绝消息必须点明那条纪律")
        self.assertIn("src.py", p.stderr, "必须列出当前有哪些改动")
        # ★ 关键断言：它**没有动任何文件**（不只是"退出了"）
        self.assertEqual(before_src + "# 一处未提交的改动\n", self.repo.read("src.py"))
        self.assertEqual(dirty_before, self.repo.porcelain(), "拒绝运行不得改变工作区")
        self.assertEqual([], self.repo.log_lines(), "被拒绝的一次不该写日志（它什么都没跑）")

    def test_未跟踪文件也算脏(self) -> None:
        # ⚠️ 未跟踪文件不在 `git checkout --` 的管辖范围内：留着它们，
        #    "还原后干净"这条校验就会失去意义（工具会以为脏是自己造成的）。
        self.repo.write("untracked.py", "print(1)\n")
        p = self.mutate(expect=2)
        self.assertIn("untracked.py", p.stderr)


# ===========================================================================
# ② 编译失败 ⇒ 变异无效，**不计入结果**（不得报成"被捕获"）
# ===========================================================================

class CompileGate(MutateTestBase):

    def test_编译失败判为无效并且不跑测试(self) -> None:
        # 测试命令成功时留下一个标记文件：用来证明"测试根本没跑"。
        self.repo.write("marker-test-ran.sh",
                        "#!/bin/sh\ntouch test-did-run\n" + GREEN, exec=True)
        self.repo._git("add", "-A")
        self.repo._git("commit", "-qm", "marker")

        p = self.repo.run(
            "run", "--name", "I1", "--file", "src.py",
            "--replace", "return 1", "--with", "return (",
            "--test-cmd", "./marker-test-ran.sh", "--compile-cmd", "./badcompile.sh",
            expect=3,
        )

        self.assertIn("变异无效（编译失败）", p.stdout)
        self.assertIn("不计入结果", p.stdout)
        self.assertNotIn("被捕获", p.stdout, "编译失败不得被报成'被捕获'——那是本会话踩过的假读数")
        self.assertFalse((self.repo.dir / "test-did-run").exists(),
                         "编译没过就不该跑测试（跑了的话'红'会来自残留结果）")
        self.assertEqual("invalid", self.repo.log_lines()[0]["verdict"])

    def test_编译失败也要还原(self) -> None:
        self.repo.run("run", "--name", "I2", "--file", "src.py",
                      "--replace", "return 1", "--with", "return (",
                      "--test-cmd", "./red.sh", "--compile-cmd", "./badcompile.sh", expect=3)
        self.assertEqual([], self.repo.porcelain(), "编译失败也必须把变异还原掉")
        self.assertEqual("def f():\n    return 1\n", self.repo.read("src.py"))


# ===========================================================================
# ③ 跑测试前清掉旧结果（过期 XML = 假读数）
# ===========================================================================

class NoStaleResults(MutateTestBase):

    def test_跑之前删掉旧结果目录并在输出里标注(self) -> None:
        stale = self.repo.dir / "app" / "build" / "test-results" / "test"
        stale.mkdir(parents=True)
        (stale / "OLD-TEST.xml").write_text("<testsuite tests='999'/>", encoding="utf-8")
        # 测试命令：① 旧结果确实不在了才写标记 ② 无论如何都退 1（模拟"红"）。
        # ⚠️ 不能让 shim "因旧结果还在而失败"来当判据：那样"红"会来自错误的原因，
        #    与工具要防的"编译失败被当成被捕获"是同一类混淆。
        self.repo.write("assert-clean.sh",
                        "#!/bin/sh\n"
                        "[ -e ../app/build/test-results/test/OLD-TEST.xml ] || touch stale-was-deleted\n"
                        "exit 1\n", exec=True)
        self.repo._git("add", "-A")
        self.repo._git("commit", "-qm", "stale")

        p = self.repo.run(
            "run", "--name", "R1", "--file", "src.py",
            "--replace", "return 1", "--with", "return 2",
            "--test-cmd", "./assert-clean.sh", "--compile-cmd", "./green.sh",
            "--results-dir", str(stale),
        )
        self.assertIn("非缓存", p.stdout, "输出必须明确标注这次结果不是缓存的")
        self.assertIn("被捕获", p.stdout)
        self.assertTrue((self.repo.dir / "stale-was-deleted").exists(),
                        "测试开始时旧结果必须已被删掉（否则会读到过期 XML = 假读数）")
        self.assertFalse(stale.exists(), "旧结果目录应当已被删除")


# ===========================================================================
# ③b "测试没跑起来"的红也不算被捕获（红的来源不是断言）
# ===========================================================================

class NoTestsRanIsNotCaptured(MutateTestBase):

    def test_发现0条测试的红色不算被捕获(self) -> None:
        # ⚠️ 这条判据来自本任务的真实踩坑：`unittest discover` 的默认 pattern 是 `test*.py`，
        #    文件名写成交互式习惯的 `xxx_test.py` 就发现 0 条 ⇒ 退出 5 ⇒
        #    工具报"被捕获"，而实际上**什么都没验**。
        self.repo.write("no-tests.sh",
                        "#!/bin/sh\necho 'Ran 0 tests in 0.000s'\nexit 5\n", exec=True)
        self.repo._git("add", "-A")
        self.repo._git("commit", "-qm", "no tests shim")

        p = self.repo.run("run", "--name", "N1", "--file", "src.py",
                          "--replace", "return 1", "--with", "return 2",
                          "--test-cmd", "./no-tests.sh", "--compile-cmd", "./green.sh",
                          expect=3)
        self.assertIn("测试没跑起来", p.stdout)
        self.assertIn("不计入结果", p.stdout)
        # ⚠️ 判据要精确到"结论行"：解释文字里会引用"编译失败被当成被捕获"这句话，
        #    用裸的"被捕获"会误伤（第一版就是这么红的——用例自己也踩了断言半径的坑）。
        self.assertNotIn("★ 变异被捕获", p.stdout)
        self.assertEqual("invalid", self.repo.log_lines()[0]["verdict"])

    def test_正常的红不会被这条判据误伤(self) -> None:
        # 负向对照：普通失败命令（没有任何"0 条"标记）仍然要被判为"被捕获"，
        # 否则这条判据会把真红也归成无效。
        p = self.repo.run("run", "--name", "N2", "--file", "src.py",
                          "--replace", "return 1", "--with", "return 2",
                          "--test-cmd", "./red.sh", "--compile-cmd", "./green.sh")
        self.assertIn("被捕获", p.stdout)
        self.assertEqual("captured", self.repo.log_lines()[0]["verdict"])


# ===========================================================================
# ④ 默认命令形态：真实默认路径（--test 推导 + --rerun-tasks）也要被测到
# ===========================================================================

class DefaultInvocation(MutateTestBase):

    def test_默认会加_rerun_tasks_并推导编译任务(self) -> None:
        # 用假的 gradlew 记录收到的参数（不真跑 Gradle：被测的是**驱动传了什么**）
        self.repo.write("gradlew",
                        "#!/bin/sh\necho \"$@\" >> gradlew-args.txt\nexit 0\n", exec=True)
        # ⚠️ 假 gradlew 要往仓库里写它收到的参数 ⇒ 加进 .gitignore。
        #    否则跑完它会留下**未跟踪文件**，而工具会（正确地）判"还原后不干净"——
        #    那不是工具的问题，是这条用例自己制造的残留。
        self.repo.write(".gitignore", "gradlew-args.txt\n")
        self.repo._git("add", "-A")
        self.repo._git("commit", "-qm", "gradlew shim")

        p = self.repo.run("run", "--name", "D1", "--file", "src.py",
                          "--replace", "return 1", "--with", "return 2",
                          "--test", ":app:test")
        args = self.repo.read("gradlew-args.txt").splitlines()
        self.assertIn("--offline :app:compileTestKotlin", args, f"应当先编译：{args}")
        self.assertIn("--offline :app:test --rerun-tasks", args, f"测试必须强制重跑：{args}")
        self.assertLess(args.index("--offline :app:compileTestKotlin"),
                        args.index("--offline :app:test --rerun-tasks"),
                        "编译必须在测试之前")
        self.assertEqual([], self.repo.porcelain(), "假 gradlew 改了工作区？不该")
        # 假 gradlew 两次都退 0 ⇒ 变异存活（顺带验了存活路径）
        self.assertEqual("survived", self.repo.log_lines()[0]["verdict"])


# ===========================================================================
# ⑤ 还原 + 校验：还原由工具负责，还原不干净必须报错
# ===========================================================================

class Restore(MutateTestBase):

    def test_被捕获之后工作区干净且日志追加一条(self) -> None:
        p = self.mutate()
        self.assertIn("被捕获", p.stdout)
        self.assertIn("工作区已干净", p.stdout)
        self.assertEqual([], self.repo.porcelain())
        self.assertEqual("def f():\n    return 1\n", self.repo.read("src.py"))
        lines = self.repo.log_lines()
        self.assertEqual(1, len(lines))
        self.assertEqual("captured", lines[0]["verdict"])
        self.assertEqual(["src.py"], lines[0]["files"])

    def test_补丁脚本新建的未跟踪文件无法被_worktree_还原_必须报错(self) -> None:
        # ⚠️ `git checkout --` 管不到未跟踪文件。这类残留必须**报错**，
        #    而不是默默继续（否则下一次运行会被自己的工作区检查莫名其妙地拒掉）。
        self.repo.write("patch_create.py", (
            "import pathlib, sys\n"
            "root = pathlib.Path(sys.argv[1])\n"
            "(root / 'brand-new.py').write_text('x = 1\\n')\n"
            "(root / 'src.py').write_text((root / 'src.py').read_text() + '# mutated\\n')\n"
        ))
        self.repo._git("add", "-A")
        self.repo._git("commit", "-qm", "patch script")

        p = self.repo.run("run", "--name", "L1", "--patch", "patch_create.py",
                          "--test-cmd", "./green.sh", "--compile-cmd", "./green.sh", expect=4)
        self.assertIn("仍不干净", p.stderr)
        self.assertIn("brand-new.py", p.stderr, "要指出哪个残留是未跟踪的")
        self.assertIn("未跟踪", p.stderr, "要说清为什么 checkout 管不到它")
        # 已跟踪的那个文件仍然被还原了（工具做了它能做的部分）
        self.assertEqual("def f():\n    return 1\n", self.repo.read("src.py"))


# ===========================================================================
# ⑥ 日志：只追加、不改写
# ===========================================================================

class AppendOnlyLog(MutateTestBase):

    def test_两次调用追加两行且旧行逐字未变(self) -> None:
        self.mutate()
        first = (self.repo.dir / ".git" / "mutate-log.jsonl").read_text(encoding="utf-8")
        self.mutate("--name", "T2", "--replace", "return 1", "--with", "return 7")
        after = (self.repo.dir / ".git" / "mutate-log.jsonl").read_text(encoding="utf-8")
        self.assertTrue(after.startswith(first), "旧行必须逐字未变——日志是证据，不是状态")
        self.assertEqual(2, len(after.strip().splitlines()))

    def test_日志不弄脏工作区(self) -> None:
        # 日志放在 .git/ 里正是为了这一点：否则下一次调用会被自己的工作区检查拒掉。
        self.mutate()
        self.assertEqual([], self.repo.porcelain())

    def test_存活时给出显著横幅(self) -> None:
        p = self.repo.run("run", "--name", "S1", "--file", "src.py",
                          "--replace", "return 1", "--with", "return 3",
                          "--test-cmd", "./green.sh", "--compile-cmd", "./green.sh")
        self.assertIn("变异存活", p.stdout)
        self.assertIn("不是失败", p.stdout, "必须明确写清'绿'不是失败")
        self.assertIn("断言", p.stdout, "必须说清存活意味着断言有缺口")
        self.assertEqual(0, p.returncode, "默认返回 0：存活是有价值的结果，不是命令失败")

    def test_fail_on_survived_时才返回非零(self) -> None:
        p = self.repo.run("run", "--name", "S2", "--file", "src.py",
                          "--replace", "return 1", "--with", "return 3",
                          "--test-cmd", "./green.sh", "--compile-cmd", "./green.sh",
                          "--fail-on-survived")
        self.assertEqual(1, p.returncode, "CI 语义下存活要能被脚本抓住")

    def test_log_子命令把日志打成表并点出存活项(self) -> None:
        self.repo.run("run", "--name", "S3", "--file", "src.py",
                      "--replace", "return 1", "--with", "return 3",
                      "--test-cmd", "./green.sh", "--compile-cmd", "./green.sh")
        p = self.repo.run("log")
        self.assertIn("S3", p.stdout)
        self.assertIn("存活", p.stdout)


# ===========================================================================
# ⑥b git worktree：`.git` 是**文件**不是目录（本工具自己踩过的坑）
# ===========================================================================

class WorksInGitWorktree(unittest.TestCase):
    """本团队的每个任务都在 `git worktree` 里干活，故这条必须测。

    ⚠️ 本工具**自己踩过**：日志路径原先拼成 `<repo>/.git/mutate-log.jsonl`，
       而 worktree 里 `.git` 是**文件**（内容 `gitdir: /主仓库/.git/worktrees/xxx`），
       `mkdir(exist_ok=True)` 于是抛 `FileExistsError`——而且它发生在 `finally` 里，
       退出码变成 1（traceback）、日志一行都没写。
    ⚠️ 为什么普通临时仓库测不出来：那里的 `.git` 是真目录，"拼字符串"恰好也对。
       所以这条用例刻意造**真 worktree**（`git worktree add`），而不是 `git init` 一个目录。
    """

    def test_worktree_里也能写日志且不弄脏工作区(self) -> None:
        base = Path(tempfile.mkdtemp(prefix="nmlite-mutate-wt-"))
        try:
            main = base / "main"
            main.mkdir()
            run = lambda *a, cwd=None: subprocess.run(  # noqa: E731
                ["git", *a], cwd=str(cwd or main), capture_output=True, text=True)
            run("init", "-q", ".")
            run("config", "user.email", "t@example.invalid")
            run("config", "user.name", "test")
            (main / "src.py").write_text("def f():\n    return 1\n", encoding="utf-8")
            (main / "green.sh").write_text(GREEN, encoding="utf-8")
            (main / "red.sh").write_text(RED, encoding="utf-8")
            (main / "green.sh").chmod(0o755)
            (main / "red.sh").chmod(0o755)
            run("add", "-A")
            run("commit", "-qm", "init")

            wt = base / "wt"
            p = run("worktree", "add", str(wt), "-b", "wt-branch")
            self.assertEqual(0, p.returncode, p.stderr)
            # 前置条件：worktree 里的 .git 确实是**文件**
            self.assertTrue((wt / ".git").is_file(), "worktree 的 .git 应当是文件")

            out = subprocess.run(
                [sys.executable, str(TOOL), "--repo", str(wt), "run",
                 "--name", "WT1", "--file", "src.py",
                 "--replace", "return 1", "--with", "return 2",
                 "--test-cmd", "./red.sh", "--compile-cmd", "./green.sh"],
                capture_output=True, text=True,
            )
            self.assertEqual(0, out.returncode, f"worktree 里应当正常完成\n{out.stdout}\n{out.stderr}")
            self.assertIn("被捕获", out.stdout)
            self.assertIn("工作区已干净", out.stdout)
            self.assertNotIn("Traceback", out.stderr, "不得因日志路径而崩")

            # 日志落在**该 worktree 自己的** git 目录里（主仓库与 worktree 各一份）
            git_dir = run("-C", str(wt), "rev-parse", "--absolute-git-dir").stdout.strip()
            log = Path(git_dir) / "mutate-log.jsonl"
            self.assertTrue(log.is_file(), f"日志应当写在 {log}")
            self.assertIn("WT1", log.read_text(encoding="utf-8"))
            # 且没有弄脏工作区
            status = run("-C", str(wt), "status", "--porcelain").stdout.strip()
            self.assertEqual("", status, f"worktree 应当干净：{status}")
        finally:
            shutil.rmtree(base, ignore_errors=True)


# ===========================================================================
# ⑦ 用法错误：宁可停下，也不要"改了但说不清改了什么"
# ===========================================================================

class UsageErrors(MutateTestBase):

    def test_替换文本出现多次时拒绝_避免改了别的行(self) -> None:
        self.repo.write("src.py", "def f():\n    return 1\n\n\ndef g():\n    return 1\n")
        self.repo._git("add", "-A")
        self.repo._git("commit", "-qm", "two occurrences")
        p = self.repo.run("run", "--name", "U1", "--file", "src.py",
                          "--replace", "return 1", "--with", "return 2",
                          "--test-cmd", "./red.sh", "--compile-cmd", "./green.sh",
                          expect=5)
        self.assertIn("恰好 1 次", p.stderr)
        self.assertEqual([], self.repo.porcelain())

    def test_替换文本找不到时拒绝(self) -> None:
        p = self.repo.run("run", "--name", "U2", "--file", "src.py",
                          "--replace", "return 42", "--with", "return 2",
                          "--test-cmd", "./red.sh", "--compile-cmd", "./green.sh",
                          expect=5)
        self.assertIn("0 次", p.stderr)

    def test_既没有变异也没有测试命令时拒绝(self) -> None:
        self.repo.run("run", "--name", "U3", expect=5)
        self.repo.run("run", "--name", "U4", "--file", "src.py",
                      "--replace", "return 1", "--with", "return 2", expect=5)


if __name__ == "__main__":
    unittest.main(verbosity=2)
