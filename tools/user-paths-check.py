#!/usr/bin/env python3
"""校验「用户路径清单」（tools/user-paths.tsv）—— 由 tools/verify.sh 收尾调用。

★ 它防的是什么：本会话出现过「全仓全绿而用户那条路是坏的」。
  根因不是"没人写测试"，而是**没有一条测试走过用户那条路**。
  这张表把"每条用户路径至少有一条走**真实装配**的网"变成**可校验的账**：
  · 每条引用的网必须**真的存在**（文件在、方法名在）⇒ 对不上就红；
    这同时覆盖两种坏法：**路径没人钉** / **钉它的网被删或改名**；
  · 表被掏空（少于 MIN_PATHS 条）也红 —— 不许把这张网自己删掉。

⚠️ 刻意**不**因为"存在 no（已知缺口）"而红：缺口是**事实**，要报出来给人看，
  而不是让 CI 一直红着（红久了就没人看）。缺口清单由本脚本打印。
"""
import os
import re
import sys

MIN_PATHS = 10
FIELDS = 5


def repo_root() -> str:
    here = os.path.dirname(os.path.abspath(__file__))
    return os.path.dirname(here)


def main() -> int:
    root = repo_root()
    manifest = os.path.join(root, "tools", "user-paths.tsv")
    if not os.path.isfile(manifest):
        print(f"✗ 找不到用户路径清单：{manifest}", file=sys.stderr)
        return 1

    problems = []
    paths = []

    def problem(msg: str) -> None:
        # ⚠️ 即时打印：失败时人只看 tail，问题必须出现在**看得见的地方**
        problems.append(msg)
        print(f"✗ {msg}", file=sys.stderr)
    for lineno, raw in enumerate(open(manifest, encoding="utf-8").read().splitlines(), 1):
        line = raw.rstrip("\n")
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        parts = line.split("\t")
        if len(parts) != FIELDS:
            problem(f"{manifest}:{lineno} 列数 = {len(parts)}（要求 {FIELDS}，TAB 分隔）：{line[:80]}")
            continue
        pid, who, steps, net, real = (p.strip() for p in parts)
        if real not in ("yes", "no"):
            problem(f"{manifest}:{lineno} 第 5 列必须是 yes/no，实际 = {real!r}")
            continue
        if real == "no":
            paths.append({"id": pid, "who": who, "steps": steps, "net": None, "real": real})
            continue
        if "::" not in net:
            problem(f"{manifest}:{lineno} 第 4 列必须是 <文件相对路径>::<测试方法名>，实际 = {net!r}")
            continue
        rel, method = net.split("::", 1)
        src = os.path.join(root, rel)
        if not os.path.isfile(src):
            problem(f"{manifest}:{lineno} 引用的测试文件不存在：{rel}")
            continue
        text = open(src, encoding="utf-8").read()
        # 方法名照抄（反引号里的中文也算），故做一次**字面**查找：
        # 既接受 `fun \`名字\`(` 也接受 `fun 名字(`
        if not re.search(r"fun\s+`?" + re.escape(method) + r"`?\s*\(", text):
            problem(
                f"{manifest}:{lineno} 引用的测试方法在文件里找不到：{rel}::{method}\n"
                "    ⇒ 要么这条路径**没人钉**了，要么那条网被**删掉/改名**了 —— 两者都必须有人看一眼",
            )
            # ⚠️ 仍然把这一条**计入清单**（标成"没钉上"）：否则失败时总数会变小，
            #    看起来像"路径凭空少了"而不是"这条路径的网没了"（我第一版就这么误导过）。
            paths.append({"id": pid, "who": who, "steps": steps, "net": net + "（找不到！）", "real": "no"})
            continue
            continue
        paths.append({"id": pid, "who": who, "steps": steps, "net": net, "real": real})

    print("── 用户路径清单 ────────────────────────────────")
    pinned = [p for p in paths if p["real"] == "yes"]
    gaps = [p for p in paths if p["real"] == "no"]
    for p in paths:
        mark = "✓" if p["real"] == "yes" else "⚠"
        net = p["net"] or "（没有网）"
        print(f"  {mark} {p['id']} [{p['who']}] {p['steps'][:34]:<34} ← {net}")
    print(f"  共 {len(paths)} 条：有网 {len(pinned)} / 缺口 {len(gaps)}")

    if len(paths) < MIN_PATHS:
        problem(f"清单只有 {len(paths)} 条（要求 ≥{MIN_PATHS}）—— 这张网不许被掏空")
    if gaps:
        print("  ⚠️ 已知缺口（今天没有走真实装配的网，需人工验收或补网）：")
        for p in gaps:
            print(f"     · {p['id']} [{p['who']}] {p['steps']}")

    if problems:
        print(f"✗ 用户路径清单校验失败（{len(problems)} 个问题，见上）", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
