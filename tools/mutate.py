#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
mutate.py —— 变异驱动（把"先提交再变异"从纪律落成工具强制）

============================================================================
【四句话讲清这个工具（也是 tools/README.md 的正文）】

① **为什么必须"先提交"**：本工具用 `git checkout --` 还原变异，而它只还原**已提交**的内容。
   工作区里任何未提交的改动都会被一起抹掉——本会话已经这样丢过四次（一次 511 行）。
   于是工具把这件事变成前置条件：`git status --porcelain` 非空就**拒绝运行**，
   而不是"提醒一句然后照跑"。

② **编译失败为什么不算"被捕获"**：变异写错（引用不存在的成员、括号不配对）会让
   **编译**失败，测试根本没跑。此时"红"来自残留的旧结果，而不是断言有牙——
   把它记成"被捕获"是本会话踩过的另一类假读数。故工具**先编译再跑测试**，
   编译不过就判 `invalid`，并明确写"不计入结果"。

②' **判据优先机器可读信号**（曾经的伤疤，见 README「判据的已知易错点」）：
   Gradle 任务读 `build/test-results/**/*.xml` 的 `tests` 求和（0 条 ⇒ invalid），
   **不读** Gradle 的输出文本——因为每个"没有 Java 源"的任务都会打
   `> Task :x:processResources NO-SOURCE`，任何 Gradle 运行都含它。
   曾经用裸 `NO-SOURCE` 做子串匹配 ⇒ **对任何 Gradle 目标恒报"变异无效"**。
   非 Gradle 的 `--test-cmd` 仍用文本判据，但已收窄（裸 NO-SOURCE 已删除）。

③ **"绿"（变异存活）为什么是**有价值的结果**：它意味着**断言没覆盖到这条路径**——
   是发现缺口的信号，不是工具失败。故工具给它一条显著的成功式横幅，并给出退出码语义
   （见下），而不是混进"失败"里。

④ **怎么读那个日志**：每次调用往 `<git 目录>/mutate-log.jsonl` **追加一行 JSON**
   （只追加、不改写：它是"这些变异真的跑过"的证据；放在 `.git/` 里是为了不弄脏工作区，
   否则下一次调用会被自己的工作区检查拒掉）。用 `mutate.py log` 打印成表，
   或 `cat .git/mutate-log.jsonl` 看原始行。

============================================================================
【调用形态（真实例子，见 tools/README.md）】

  python3 tools/mutate.py run \
    --name "AM6 命令在引擎之外额外发 RPC" \
    --file app/src/main/kotlin/com/nmlite/app/CheckRun.kt \
    --replace 'val report = try {' --with 'runBlocking { plan.runs.forEach { transport.rpc(Rpc("<rpc/>", "x")) } }
            val report = try {' \
    --test ':app:test'

  # 复杂变异（多文件/多处）用补丁脚本：脚本自己去改文件，**还原仍由本工具负责**
  python3 tools/mutate.py run --name CM7b --patch build/clpatch-CM7b.py --test ':plugin-loader:loaderTest'

============================================================================
【退出码（刻意把"工具是否正常"与"变异结局"分开）】

  0  工具正常完成（结局是"被捕获"还是"存活"看输出/日志的 verdict 字段）
  1  **变异存活**（绿）—— 仅在 `--fail-on-survived` 时返回，供 CI 用；
     默认返回 0，因为"绿"是有价值的结果，不是命令失败
  2  拒绝运行：工作区不干净（先提交再变异）★ 本工具存在的首要理由
  3  变异无效：编译失败，**不计入结果**
  4  还原后工作区仍不干净（`git checkout --` 管不到未跟踪文件）
  5  用法错误（缺参数、参数自相矛盾）

============================================================================
【不做的事（刻意）】
  · 不替调用者决定"变异该改成什么"——那是人的判断；
  · 不写"预期结局"进日志当成通过条件——日志记的是**事实**（编译过没过、红了几条）；
  · 不自动修复"存活"——那是下一步人工动作，工具只把信号放大。
"""

from __future__ import annotations

import argparse
import datetime as _dt
import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

EXIT_OK = 0
EXIT_SURVIVED = 1
EXIT_REFUSED = 2
EXIT_INVALID = 3
EXIT_RESTORE = 4
EXIT_USAGE = 5

VERDICT_CAPTURED = "captured"      # 红：断言有牙
VERDICT_SURVIVED = "survived"      # 绿：断言有缺口（有价值）
VERDICT_INVALID = "invalid"        # 编译失败：不计入


# ---------------------------------------------------------------------------
# git 辅助
# ---------------------------------------------------------------------------

def git(repo: Path, *args: str, check: bool = True) -> subprocess.CompletedProcess:
    p = subprocess.run(
        ["git", "-C", str(repo), *args],
        capture_output=True, text=True,
    )
    if check and p.returncode != 0:
        raise RuntimeError(f"git {' '.join(args)} 失败（{p.returncode}）：{p.stderr.strip() or p.stdout.strip()}")
    return p


def repo_root_of(path: Path) -> Path:
    p = git(path, "rev-parse", "--show-toplevel", check=False)
    if p.returncode != 0:
        raise RuntimeError(f"{path} 不在 git 仓库里：{p.stderr.strip()}")
    return Path(p.stdout.strip())


def git_dir(repo: Path) -> Path:
    """真正的 git 目录（**不是** `<repo>/.git`）。

    ⚠️⚠️ 【为什么必须问 git 而不是拼字符串 —— 这条是本工具自己踩出来的】
    在 **git worktree** 里 `<repo>/.git` 是一个**文件**（内容形如 `gitdir: /主仓库/.git/worktrees/xxx`），
    不是目录。日志路径若写成 `<repo>/.git/mutate-log.jsonl`，
    `mkdir(parents=True, exist_ok=True)` 会抛 `FileExistsError`（父路径存在但不是目录），
    而且它发生在 finally 里 ⇒ 退出码变成 1（traceback），日志一行都没写。
    ⚠️ 更糟的是：**本团队的每个任务都在 worktree 里干活**，
       所以这个 bug 会命中每一次正常使用，而临时仓库（`.git` 是真目录）测不出来。
    `git rev-parse --absolute-git-dir` 在主仓库与 worktree 下都给出正确的目录
    （worktree 下是 `/主仓库/.git/worktrees/<名字>`）⇒ 每个 worktree 有自己的日志。
    """
    out = git(repo, "rev-parse", "--absolute-git-dir").stdout.strip()
    d = Path(out)
    if not d.is_dir():
        raise RuntimeError(f"git 报出的 git 目录不是目录：{d}")
    return d


def default_log_path(repo: Path) -> Path:
    """默认日志：`<git 目录>/mutate-log.jsonl`。

    ⚠️ 放在 git 目录里是为了**不弄脏工作区**：否则第一次调用写出日志之后，
    第二次调用会被它自己的工作区检查拒掉（实测过）。
    """
    return git_dir(repo) / "mutate-log.jsonl"


def porcelain(repo: Path) -> list[str]:
    """工作区状态（含未跟踪）。空列表 = 干净。

    ⚠️ 用 `--porcelain` 而不是人读的 `status`：后者受配置（颜色/分栏）影响，不适合当判据。
    """
    out = git(repo, "status", "--porcelain").stdout
    return [line for line in out.splitlines() if line.strip()]


def changed_tracked_files(repo: Path) -> list[str]:
    """已被修改的**跟踪**文件（未跟踪文件不算：`git checkout --` 本来就管不到它们）。"""
    out = git(repo, "diff", "--name-only").stdout
    return [line for line in out.splitlines() if line.strip()]


# ---------------------------------------------------------------------------
# 任务名推导（默认值，可被显式参数覆盖）
# ---------------------------------------------------------------------------

def derive_compile_tasks(test_task: str) -> list[str]:
    """由测试任务推出"跑它能编译过"的任务。

    `:app:test`        → `:app:compileTestKotlin`
    `:mod:loaderTest`  → `:mod:compileLoaderTestKotlin`（本仓的自定义源集）
    推导不出来就返回空：此时工具**无法**给出编译门（会在输出里说明），
    调用者应用 `--compile-cmd` 显式给出。
    """
    m = re.fullmatch(r":([A-Za-z0-9_.-]+):([A-Za-z0-9_-]+)", test_task)
    if not m:
        return []
    module, task = m.group(1), m.group(2)
    if task == "test":
        return [f":{module}:compileTestKotlin"]
    if task.endswith("Test"):
        return [f":{module}:compile{task[0].upper()}{task[1:]}Kotlin"]
    return []


def derive_results_dirs(repo: Path, test_task: str) -> list[Path]:
    """测试结果目录（用来在跑之前删掉，避免读到过期 XML）。

    `:app:test` → `app/build/test-results/test`（按 Gradle 约定），并以**实际存在**为准。
    找不到就不删（不是错误），但 `--rerun-tasks` 仍然保证结果不是缓存的。
    """
    m = re.fullmatch(r":([A-Za-z0-9_.-]+):([A-Za-z0-9_-]+)", test_task)
    if not m:
        return []
    module, task = m.group(1), m.group(2)
    cand = repo / module / "build" / "test-results" / task
    return [cand] if cand.parent.is_dir() else []


# ---------------------------------------------------------------------------
# 变异应用
# ---------------------------------------------------------------------------

def apply_edits(repo: Path, edits: list[tuple[str, str, str]]) -> list[str]:
    """(file, old, new) 逐条**精确替换**（old 必须恰好出现一次）。

    ⚠️ 要求"恰好一次"是刻意的：写成"改第一处"会让变异悄悄地改了别的行，
    而报告里的"改了什么"就与事实不符——变异实验的可信度全靠这一点。
    """
    touched = []
    for rel, old, new in edits:
        f = repo / rel
        if not f.is_file():
            raise RuntimeError(f"变异要改的文件不存在：{rel}")
        text = f.read_text(encoding="utf-8")
        n = text.count(old)
        if n != 1:
            raise RuntimeError(
                f"{rel} 里待替换的文本出现 {n} 次（要求恰好 1 次）：{old[:80]!r}；"
                "请把 OLD 写得更具体，否则'改了什么'与事实不符"
            )
        f.write_text(text.replace(old, new, 1), encoding="utf-8")
        touched.append(rel)
    return touched


def apply_patch_script(repo: Path, script: Path, env_extra: dict) -> None:
    """跑补丁脚本（脚本自己改文件）。还原仍由本工具负责——调用者不许写还原那一步。"""
    if not script.is_file():
        raise RuntimeError(f"补丁脚本不存在：{script}")
    env = dict(os.environ)
    env.update(env_extra)
    p = subprocess.run(
        [sys.executable, str(script), str(repo)],
        capture_output=True, text=True, cwd=str(repo), env=env,
    )
    if p.returncode != 0:
        raise RuntimeError(f"补丁脚本失败（{p.returncode}）：\n{p.stdout}\n{p.stderr}")
    if p.stdout.strip():
        print(f"  [补丁脚本] {p.stdout.strip()}")


# ---------------------------------------------------------------------------
# 跑命令
# ---------------------------------------------------------------------------

def run_cmd(cmd: str, repo: Path, timeout: int) -> tuple[int, str]:
    print(f"  $ {cmd}")
    try:
        p = subprocess.run(
            cmd, shell=True, cwd=str(repo), capture_output=True, text=True, timeout=timeout,
        )
    except subprocess.TimeoutExpired:
        return 124, f"命令超时（{timeout}s）：{cmd}"
    return p.returncode, (p.stdout or "") + (p.stderr or "")


# ============================================================================
# 判据（裁决"这次变异算不算被捕获"）——**优先机器可读信号**
#
# ⚠️⚠️ 【为什么改成读 XML，而不是读输出文本】
#   本工具在同一处已经栽了**三次**，病灶是同一个：**判据靠读文本，而文本里有无关的噪声**。
#     ① `unittest discover` 默认 pattern 不匹配 ⇒ 发现 0 条 ⇒ 假"被捕获"
#     ② worktree 里 `.git` 是文件 ⇒ 崩在 finally（与读文本无关，但同属"环境假设"）
#     ③ **裸 `NO-SOURCE` 子串** ⇒ 恒报"变异无效"：Gradle 给每个"没有 Java 源"的任务
#        都打 `> Task :x:processResources NO-SOURCE`，于是**任何** Gradle 运行都命中它
#        ⇒ 对**任何** Gradle 目标恒判"0 条测试"。内网成员与 Lead 实测复现过
#        （工具说"没跑起来"，而同一份输出里明明有 `114 tests completed, 2 failed`）。
#    ①②③ 的教训：**别去猜文本，去读机器可读的事实**。
#    Gradle 侧的机器可读事实就是 `build/test-results/**/*.xml` 的 `tests` 属性：
#    它由测试框架自己写、不受 Gradle 输出文案影响，且能区分两种**含义不同**的情况：
#      · XML 存在但 `tests="0"`  ⇒ 测试跑了，但一条用例都没执行
#      · XML 根本不存在          ⇒ 测试任务很可能压根没跑（`No tests found` / NO-SOURCE / 早失败）
#    ⚠️ 文本判据**保留但收窄**（`--test-cmd` 走非 Gradle 时还需要它）：
#       裸的 `NO-SOURCE` 已删除——它必须与"**测试任务本身**被标 NO-SOURCE"区分开。
# ============================================================================

VERDICT_SOURCE_XML = "xml"
VERDICT_SOURCE_TEXT = "text"

# 非 Gradle（`--test-cmd`）场景的文本标志。⚠️ 每条都要**尽量不容易被无关噪声命中**。
NO_TESTS_MARKERS_TEXT = (
    "ran 0 tests",                      # unittest 的汇总行
    "no tests found",                   # Gradle: `No tests found for given includes: [...]`
    "test events were not received",    # Gradle: 测试 JVM 没起来
)

# 只有**测试任务自己**被标 NO-SOURCE 才算"没测试"（而不是 processResources 之类的无关任务）。
# ⚠️ 裸 `NO-SOURCE` 会命中 `> Task :x:processResources NO-SOURCE` —— 那是本缺陷的成因。
NO_TESTS_PATTERN_TEXT = (
    re.compile(r">\s*Task\s+\S*:test\S*\s+NO-SOURCE", re.I),
)


def looks_like_no_tests_ran(output: str) -> bool:
    """文本判据（**只**用于非 Gradle 的 `--test-cmd`）。

    ⚠️ 用它之前先问：有没有机器可读的信号？有就别用这个。
    """
    low = output.lower()
    if any(m in low for m in NO_TESTS_MARKERS_TEXT):
        return True
    return any(p.search(output) for p in NO_TESTS_PATTERN_TEXT)


def read_xml_totals(results_dirs: list[Path]) -> tuple[int, int, int]:
    """机器可读判据：把测试结果 XML 的 `tests` / `failures+errors` 求和。

    返回 (xml 文件数, tests 总数, failures+errors 总数)。

    ⚠️ 只读 `tests=` 与 `failures=`/`errors=` 这几个属性，**不解析**用例名与堆栈：
        本工具只需要"跑了几条、红了几条"，多解析一分就多一分对 JUnit XML 方言的假设。
    ⚠️ 忽略 `binary/` 之类的非 XML 内容（Gradle 会在结果目录里放二进制输出）。
    """
    files = 0
    tests = 0
    bad = 0
    for d in results_dirs:
        if not d.is_dir():
            continue
        for xml in sorted(d.rglob("*.xml")):
            text = xml.read_text(encoding="utf-8", errors="replace")
            m = re.search(r"<testsuite\b[^>]*>", text)
            if not m:
                continue
            head = m.group(0)
            files += 1
            tests += int((re.search(r'\btests="(\d+)"', head) or
                          re.search(r'\btests="(\d+)"', text) or
                          _ZERO).group(1))
            for attr in ("failures", "errors"):
                mm = re.search(rf'\b{attr}="(\d+)"', head)
                if mm:
                    bad += int(mm.group(1))
    return files, tests, bad


_ZERO = re.compile(r"(0)")


def count_test_failures(output: str) -> tuple[int, int]:
    """从 Gradle/JUnit 输出里数"红了几条"。

    返回 (失败数, 执行数)。⚠️ 只认 Gradle 自己的汇总行——`FAILED` 字样在
    "任务失败"与"用例失败"里都出现，用汇总行才分得清。
    """
    fails = 0
    executed = 0
    for line in output.splitlines():
        m = re.search(r"(\d+)\s+tests completed(?:,\s*(\d+)\s+failed)?", line)
        if m:
            executed += int(m.group(1))
            fails += int(m.group(2) or 0)
            continue
        # 自建测试命令（非 Gradle）用的通用形态：`FAILED` 开头的用例行
        m2 = re.search(r"^\s*(\d+)\s+failed", line)
        if m2:
            fails = max(fails, int(m2.group(1)))
    return fails, executed


# ---------------------------------------------------------------------------
# 主流程
# ---------------------------------------------------------------------------

def cmd_run(args: argparse.Namespace) -> int:
    repo = Path(args.repo).resolve()
    log_path = Path(args.log) if args.log else default_log_path(repo)

    # ---- ① 开工前检查工作区（本工具存在的首要理由）----
    dirty = porcelain(repo)
    if dirty:
        print("✗ 拒绝运行：工作区不干净 —— **先提交再变异**。", file=sys.stderr)
        print(
            "\n  原因：本工具用 `git checkout --` 还原变异，它只还原**已提交**的内容。\n"
            "        任何未提交的改动都会被一起抹掉——本会话已经这样丢过四次（一次 511 行）。\n"
            "  处置：`git add -A && git commit`（或 `git stash`）之后再来。\n",
            file=sys.stderr,
        )
        print("  当前改动：", file=sys.stderr)
        for line in dirty:
            print(f"    {line}", file=sys.stderr)
        return EXIT_REFUSED

    edits = [(f, o, n) for f, o, n in (args.edit or [])]
    if args.replace is not None:
        if not args.file:
            print("✗ --replace/--with 必须配 --file", file=sys.stderr)
            return EXIT_USAGE
        edits.append((args.file, args.replace, args.with_text))
    if not edits and not args.patch:
        print("✗ 必须给出变异：`--file/--replace/--with` 或 `--patch <脚本>`", file=sys.stderr)
        return EXIT_USAGE

    test_cmd = args.test_cmd or (f"./gradlew --offline {args.test} --rerun-tasks" if args.test else None)
    if not test_cmd:
        print("✗ 必须给出测试：`--test ':app:test'` 或 `--test-cmd '<命令>'`", file=sys.stderr)
        return EXIT_USAGE

    # 判据来源：能给 Gradle 任务名就用**机器可读**的 XML（默认），否则用收窄后的文本。
    source = args.verdict_source
    if source == "auto":
        source = VERDICT_SOURCE_XML if args.test else VERDICT_SOURCE_TEXT

    # XML 模式必须有能解析出来的结果目录；**不静默退化**成文本判据——
    # 那正是本缺陷的成因（拿文本当事实）。宁可报错让人显式给 --results-dir。
    xml_dirs: list[Path] = [Path(d) for d in (args.results_dir or [])]
    if source == VERDICT_SOURCE_XML and not xml_dirs:
        if not args.test:
            print(
                "✗ 判据来源选了 xml，但既没给 --test（无法推导结果目录）也没给 --results-dir。\n"
                "  处置：给 `--test ':模块:任务'`（自动推导 build/test-results/<任务>），"
                "或显式 `--results-dir <目录>`；也可 `--verdict-source text` 走文本判据。",
                file=sys.stderr,
            )
            return EXIT_USAGE
        xml_dirs = [repo / "build" / "test-results"]  # 占位：下面用 derive 覆盖
        xml_dirs = derive_results_dirs(repo, args.test)
        if not xml_dirs:
            parent = repo / (re.fullmatch(r":([A-Za-z0-9_.-]+):", args.test).group(1)
                             if re.fullmatch(r":([A-Za-z0-9_.-]+):[A-Za-z0-9_-]+", args.test) else "")
            cand = parent / "build" / "test-results"
            if cand.is_dir():
                xml_dirs = [cand]
        if not xml_dirs:
            # 结果目录**还不存在**是正常的（第一次跑之前它不存在）⇒ 用约定路径，
            # 跑完之后再读；读不到就是"没产出 XML"——那正是要判 invalid 的情况之一。
            m = re.fullmatch(r":([A-Za-z0-9_.-]+):([A-Za-z0-9_-]+)", args.test)
            if not m:
                print(f"✗ 无法从 `--test {args.test}` 推导结果目录；请给 --results-dir",
                      file=sys.stderr)
                return EXIT_USAGE
            xml_dirs = [repo / m.group(1) / "build" / "test-results" / m.group(2)]
    if source == VERDICT_SOURCE_XML:
        print(f"判据计划  : 读测试结果 XML（{xml_dirs[0] if xml_dirs else '?'}…）——")
        print("            机器可读：不受 Gradle 输出文案影响（裸 NO-SOURCE 曾导致恒判'无效'）")

    compile_cmds = list(args.compile_cmd or [])
    if not compile_cmds and args.test:
        compile_cmds = [f"./gradlew --offline {t}" for t in derive_compile_tasks(args.test)]

    print(f"=== 变异 {args.name} ===")
    if args.what:
        print(f"意图      : {args.what}")
    print(f"测试任务  : {test_cmd}")

    touched: list[str] = []
    outcome = None
    compile_detail = "（未做编译门）"
    final_code = EXIT_OK
    try:
        # ---- 施加变异（还原由 finally 负责）----
        if args.patch:
            # ⚠️ 相对路径按**仓库根**解析，不是按调用者的当前目录：调用者写
            #    `--patch build/clpatch.py` 指的是"仓库里的 build/clpatch.py"，
            #    而调用者可能从任何目录发起（本仓的习惯是 worktree 根，但别依赖它）。
            script = Path(args.patch)
            if not script.is_absolute():
                script = repo / script
            apply_patch_script(repo, script, {})
        if edits:
            touched = apply_edits(repo, edits)
        touched = sorted(set(touched) | set(changed_tracked_files(repo)))
        if not touched:
            print("✗ 变异没有改动任何已跟踪文件——这不是一次变异实验", file=sys.stderr)
            return EXIT_USAGE
        diffstat = git(repo, "diff", "--stat").stdout.strip().splitlines()
        print("改了什么  :")
        for line in diffstat:
            print(f"    {line.strip()}")

        # ---- ② 先编译（编译不过 ⇒ 变异无效，**不跑测试**）----
        compile_ok = True
        compile_detail = "（未做编译门：无法从任务名推导编译任务，且未给 --compile-cmd）"
        if compile_cmds:
            for c in compile_cmds:
                rc, out = run_cmd(c, repo, args.timeout)
                if rc != 0:
                    compile_ok = False
                    compile_detail = f"失败（{c}，退出 {rc}）"
                    print("编译      : ✗ " + compile_detail)
                    print(tail(out, 15))
                    break
            else:
                compile_detail = "通过（" + "、".join(compile_cmds) + "）"
                print("编译      : ✓ " + compile_detail)

        if not compile_ok:
            outcome = {
                "verdict": VERDICT_INVALID,
                "failures": None, "executed": None, "test_ran": False,
                "detail": "变异无效（编译失败），不计入结果",
            }
            print()
            print("结果      : ⚠ 变异无效（编译失败），**不计入结果**")
            print("为什么    : 编译不过 ⇒ 测试根本没跑；此时的'红'只会来自残留的旧结果，")
            print("            把它当成'断言有牙'是假读数（本会话踩过）。")
            return EXIT_INVALID
        else:
            # ---- ③ 清旧结果（过期 XML = 假读数）----
            dirs = xml_dirs
            removed = []
            for d in dirs:
                if d.is_dir():
                    shutil.rmtree(d)
                    removed.append(str(d))
            cache_note = "本次结果**非缓存**：已删旧结果目录 " + (
                "、".join(removed) if removed else "（按约定没找到，用 --rerun-tasks 兜住）"
            )
            print(f"旧结果    : {cache_note}")

            # ---- ④ 跑测试 ----
            rc, out = run_cmd(test_cmd, repo, args.timeout)
            print(f"退出码    : {rc}")

            # ---- ④b 裁决：Gradle 走**机器可读**的 XML；非 Gradle 走**收窄后的**文本 ----
            if source == VERDICT_SOURCE_XML:
                xml_files, xml_tests, xml_bad = read_xml_totals(dirs)
                print(f"判据来源  : 测试结果 XML（{xml_files} 个文件 / {xml_tests} 条用例 / "
                      f"{xml_bad} 条失败或错误）")
                if xml_files == 0:
                    outcome = {
                        "verdict": VERDICT_INVALID,
                        "failures": None, "executed": 0, "test_ran": False,
                        "detail": "没有测试结果 XML：测试任务很可能压根没跑",
                    }
                    print()
                    print("结果      : ⚠ 变异无效（**没有测试结果 XML**），不计入结果")
                    print("为什么    : 测试任务没产出结果 XML ⇒ 它很可能压根没跑")
                    print("            （Gradle 的 `No tests found for given includes` / 任务被跳过 / 早失败）。")
                    print("            ⚠️ 这与'XML 存在但 tests=0'**不是一回事**：前者是'没跑'，")
                    print("               后者是'跑了但一条用例都没有'——两者都要查，但方向不同。")
                    print("            ⚠️ 这也是为什么判据必须读 XML：Gradle 的输出里**每个**")
                    print("               '没有 Java 源'的任务都会打 NO-SOURCE，读文本必然误判。")
                    print("处置      : 先把测试命令单独跑一遍，确认它真的执行了用例。")
                    print(tail(out, 10))
                    return EXIT_INVALID
                if xml_tests == 0:
                    outcome = {
                        "verdict": VERDICT_INVALID,
                        "failures": None, "executed": 0, "test_ran": True,
                        "detail": f"测试结果 XML 存在（{xml_files} 个）但 tests=0：一条用例都没执行",
                    }
                    print()
                    print("结果      : ⚠ 变异无效（**XML 里 tests=0**），不计入结果")
                    print(f"为什么    : {xml_files} 个结果 XML 都在，但累计 tests=0 ⇒")
                    print("            测试任务跑了却没有执行任何用例（过滤器写错/用例被全部排除）。")
                    print("            此时'绿'或'红'都不代表任何断言被验过。")
                    print("处置      : 检查测试过滤器；确认这份命令在你机器上真的跑用例。")
                    print(tail(out, 10))
                    return EXIT_INVALID
                fails, executed = xml_bad, xml_tests
                green = rc == 0 and xml_bad == 0
                counted = True
            else:
                fails, executed = count_test_failures(out)
                print("判据来源  : 输出文本（收窄后的标志；⚠️ 仅用于非 Gradle 的 --test-cmd）")
                if looks_like_no_tests_ran(out):
                    outcome = {
                        "verdict": VERDICT_INVALID,
                        "failures": None, "executed": 0, "test_ran": False,
                        "detail": "测试没跑起来（0 条），它的红不能算作'被捕获'",
                    }
                    print()
                    print("结果      : ⚠ 变异无效（测试没跑起来 / 0 条），**不计入结果**")
                    print("为什么    : 这类'红'来自**红的来源不是断言**——")
                    print("            比如 `unittest discover` 的默认 pattern 是 `test*.py`，")
                    print("            文件名不匹配就发现 0 条并以非零码退出。把它记成'断言有牙'")
                    print("            与'编译失败被当成被捕获'是同一类假读数。")
                    print("处置      : 先把测试命令单独跑一遍，确认它真的跑了用例。")
                    print(tail(out, 10))
                    return EXIT_INVALID
                green = rc == 0
                counted = fails > 0 or executed > 0

            if green:
                outcome = {
                    "verdict": VERDICT_SURVIVED,
                    "failures": 0, "executed": executed, "test_ran": True,
                    "detail": "测试全绿 ⇒ 变异存活",
                }
                print()
                print("┌────────────────────────────────────────────────────────────────────┐")
                print("│ ▲ 变异存活（绿）—— **这不是失败，这是一个有价值的发现**            │")
                print("│   含义：把这行代码改坏，测试**照样全绿** ⇒ 断言没覆盖到这条路径。  │")
                print("│   处置：为这条路径补一条会红的断言（补不上就问：它真的被测到了吗） │")
                print("└────────────────────────────────────────────────────────────────────┘")
                if args.fail_on_survived:
                    # 只有显式要 CI 语义时才把"存活"翻成非零；默认不翻（见文件头退出码说明）。
                    final_code = EXIT_SURVIVED
                    print("（--fail-on-survived：本次返回码 1）")
            else:
                # ⚠️ 解析不到失败条数时记 None，**不记 0**：0 是"量出来的"，None 是"没量到"。
                #    把"没量到"写成 0 就是在报告里写一个编造的数字（本项目的红线之一）。
                outcome = {
                    "verdict": VERDICT_CAPTURED,
                    "failures": fails if counted else None,
                    "executed": executed if counted else None,
                    "test_ran": True,
                    "detail": f"测试红了 {fails} 条（执行 {executed}）" if counted
                              else "测试非零退出，但输出里没有可解析的条数",
                }
                print()
                if counted:
                    print(f"结果      : ★ 变异被捕获（红）：{fails} 条失败（执行 {executed}）")
                else:
                    print("结果      : ★ 变异被捕获（红）：输出里没有可解析的条数（记 None，不编一个 0）")
                    print("            ⚠️ 只看到非零退出码时，请确认红确实来自断言而不是别的原因")
                print("含义      : 断言有牙——改坏这行就被抓住了。")
            print(tail(out, 25))
        return final_code
    finally:
        # ---- ⑤ 还原并**校验**干净（不干净就报错，不默默继续）----
        if touched:
            git(repo, "checkout", "--", *touched, check=False)
        left = porcelain(repo)
        if left:
            print("", file=sys.stderr)
            print("✗ 还原后工作区仍不干净：", file=sys.stderr)
            for line in left:
                print(f"    {line}", file=sys.stderr)
            print(
                "  提示：`git checkout --` 只管得到**已跟踪**的文件；上面带 `??` 的是变异"
                "新建的未跟踪文件，需要人工确认后删除。",
                file=sys.stderr,
            )
        else:
            print("还原      : ✓ 工作区已干净")
        # ---- ⑥ 追加式日志（只追加、不改写）----
        if outcome is not None:
            append_log(log_path, {
                "ts": _dt.datetime.now().astimezone().isoformat(timespec="seconds"),
                "name": args.name,
                "what": args.what,
                "test": test_cmd,
                "files": touched,
                "compile": compile_detail,
                "verdict_source": source,
                **outcome,
            })
            print(f"日志      : 已追加 1 行 → {log_path}（只追加、不改写）")
        if left:
            raise SystemExit(EXIT_RESTORE)


def append_log(path: Path, record: dict) -> None:
    """**只追加**一行 JSON。绝不改写已有内容——它是"这些变异真的跑过"的证据。"""
    if path.parent.exists() and not path.parent.is_dir():
        raise RuntimeError(
            f"日志的父路径存在但不是目录：{path.parent}。"
            "（提示：如果你手动指定了 --log 到 <repo>/.git/... —— 在 git worktree 里 "
            "`.git` 是**文件**不是目录，请改用 git 目录或换个位置。）"
        )
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("a", encoding="utf-8") as f:
        f.write(json.dumps(record, ensure_ascii=False) + "\n")


def tail(text: str, lines: int) -> str:
    body = text.strip().splitlines()
    if len(body) <= lines:
        return "\n".join("  | " + l for l in body)
    return "\n".join(
        ["  | …（前略）"] + ["  | " + l for l in body[-lines:]]
    )


def cmd_log(args: argparse.Namespace) -> int:
    repo = Path(args.repo).resolve()
    path = Path(args.log) if args.log else default_log_path(repo)
    if not path.is_file():
        print(f"（还没有日志：{path}）")
        return EXIT_OK
    rows = []
    for line in path.read_text(encoding="utf-8").splitlines():
        if line.strip():
            rows.append(json.loads(line))
    print(f"=== 变异日志 {path}（{len(rows)} 条，只追加）===")
    mark = {"captured": "★被捕获", "survived": "▲存活  ", "invalid": "⚠无效  "}
    for r in rows:
        print(
            f"{r.get('ts','?')}  {mark.get(r.get('verdict'), r.get('verdict')):8}"
            f"  {r.get('name','?'):36}  失败={r.get('failures')} 执行={r.get('executed')}"
            f"  文件={','.join(r.get('files', [])) or '-'}"
        )
    survived = [r for r in rows if r.get("verdict") == "survived"]
    if survived:
        print()
        print(f"▲ 其中 {len(survived)} 条是**存活**（绿）——它们是待补的断言缺口，不是失败：")
        for r in survived:
            print(f"    · {r.get('name')}  （{r.get('what') or r.get('detail')}）")
    return EXIT_OK


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser(
        prog="mutate.py",
        description="变异驱动：先提交再变异（工作区脏则拒绝）、先编译再跑测试（编译失败不算被捕获）、"
                    "强制 --rerun-tasks、还原由工具负责并校验干净、日志只追加。",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=__doc__,
    )
    ap.add_argument("--repo", default=".", help="仓库路径（默认当前目录的仓库根）")
    ap.add_argument("--log", default=None, help="日志文件（默认 <git 目录>/mutate-log.jsonl）")
    sub = ap.add_subparsers(dest="cmd", required=True)

    r = sub.add_parser("run", help="跑一次变异")
    r.add_argument("--name", required=True, help="变异名（写进日志；建议自带出处，如 AM6/t28）")
    r.add_argument("--what", default="", help="这次变异想验什么（写进日志，给人看）")
    r.add_argument("--file", help="要改的文件（与 --replace/--with 配对）")
    r.add_argument("--replace", help="要被替换的原文（必须恰好出现一次）")
    r.add_argument("--with", dest="with_text", help="替换成什么")
    r.add_argument("--edit", nargs=3, action="append", metavar=("FILE", "OLD", "NEW"),
                   help="多文件/多处变异，可重复")
    r.add_argument("--patch", help="补丁脚本（自己去改文件；还原仍由本工具负责）")
    r.add_argument("--test", help="测试任务，如 ':app:test'（自动加 --rerun-tasks 并推导编译任务）")
    r.add_argument("--test-cmd", help="完整测试命令（覆盖 --test；给非 Gradle 的测试用）")
    r.add_argument("--compile-cmd", action="append", help="编译门命令，可重复（覆盖自动推导）")
    r.add_argument("--results-dir", action="append",
                   help="测试结果目录（XML 判据的来源；跑之前会删掉里面的旧结果），可重复")
    r.add_argument("--verdict-source", choices=("auto", "xml", "text"), default="auto",
                   help="裁决依据：auto=有 --test 就读结果 XML、否则读收窄后的文本；"
                        "xml=只认机器可读的 XML；text=只读输出文本（非 Gradle 场景）")
    r.add_argument("--timeout", type=int, default=1800, help="单条命令超时秒数（默认 1800）")
    r.add_argument("--fail-on-survived", action="store_true",
                   help="变异存活时返回 1（给 CI 用；默认返回 0，因为'存活'是有价值的发现）")
    r.set_defaults(func=cmd_run)

    lg = sub.add_parser("log", help="把日志打印成表（只读）")
    lg.set_defaults(func=cmd_log)

    args = ap.parse_args(argv)
    args.repo = str(repo_root_of(Path(args.repo).resolve()))
    return args.func(args)


if __name__ == "__main__":
    try:
        sys.exit(main(sys.argv[1:]))
    except RuntimeError as e:
        print(f"✗ {e}", file=sys.stderr)
        sys.exit(EXIT_USAGE)
