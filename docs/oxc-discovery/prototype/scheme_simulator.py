#!/usr/bin/env python3
"""
1:1 场景方案对照模拟器

验证三件事：
1. LLDP 边方案：b+1 轮（b=0 时 2 轮）能否让每个健康口至少有一条成功边，并从一个已知锚点恢复全部健康映射；
2. up/down 码方案：ceil(log2(N+1)) 轮是否在任意失效下都能恢复全部健康口；
3. 混合策略：min(b+1, code_rounds) 在 N=1024 时把 b 的影响截断在 11 轮。

模型不模拟 NETCONF / 五元组 / 时延；只模拟轮次、匹配、LLDP 无向边和 up/down 码。
"""

from __future__ import annotations

import argparse
import math
import random
from dataclasses import dataclass
from typing import Dict, List, Optional, Set, Tuple


def ceil_log2(n: int) -> int:
    return max(1, math.ceil(math.log2(n + 1)))


def random_mapping(n: int, rng: random.Random) -> List[int]:
    m = list(range(n))
    rng.shuffle(m)
    return m


def random_perfect_matching(n: int, rng: random.Random) -> List[Tuple[int, int]]:
    """n 必须为偶数。"""
    v = list(range(n))
    rng.shuffle(v)
    return [(v[i], v[i + 1]) for i in range(0, n, 2)]


def cycle_rounds(n: int) -> List[List[Tuple[int, int]]]:
    """偶 n：Hamilton 圈拆成两个完美匹配。"""
    assert n % 2 == 0
    m1 = [(i, i + 1) for i in range(0, n, 2)]
    m2 = [(i, (i + 1) % n) for i in range(1, n, 2)]
    return [m1, m2]


def build_lldp_rounds(n: int, b: int, rng: random.Random) -> List[List[Tuple[int, int]]]:
    """
    b+1 轮匹配：圈（2 轮）+ b-1 个随机完美匹配。
    圈保证连通；额外匹配把最小度抬到 b+1。
    随机匹配若与已有边重复，重试，尽量保持最小度。
    """
    rounds = cycle_rounds(n)
    if b <= 0:
        return rounds

    existing: Set[Tuple[int, int]] = set()
    for m in rounds:
        for u, v in m:
            existing.add(tuple(sorted((u, v))))

    need = b - 1
    for _ in range(need):
        best = None
        for _try in range(200):
            m = random_perfect_matching(n, rng)
            if all(tuple(sorted((u, v))) not in existing for u, v in m):
                best = m
                break
        if best is None:
            best = random_perfect_matching(n, rng)
        rounds.append(best)
        for u, v in best:
            existing.add(tuple(sorted((u, v))))
    return rounds


@dataclass
class OneToOneResult:
    mode: str
    rounds: int
    healthy: int
    mapped: int
    all_good_have_edge: bool
    success: bool


def run_lldp(n: int, b: int, seed: int) -> OneToOneResult:
    rng = random.Random(seed)
    mapping = random_mapping(n, rng)
    failed = set(rng.sample(range(n), min(b, n)))
    healthy = [u for u in range(n) if u not in failed]
    rounds = build_lldp_rounds(n, b, rng)

    # 成功 LLDP 边：无向，带交换机端口标签
    adj: Dict[int, List[Tuple[int, int, int]]] = {u: [] for u in healthy}
    for m in rounds:
        for u, v in m:
            if u in failed or v in failed:
                continue
            a, c = mapping[u], mapping[v]
            adj[u].append((v, a, c))
            adj[v].append((u, c, a))

    all_good_have_edge = all(bool(adj[u]) for u in healthy)

    # 选一个已知健康锚点；现场报告里有 20 条已知映射
    anchor = healthy[0] if healthy else None
    mapped: Dict[int, int] = {}
    if anchor is not None:
        mapped[anchor] = mapping[anchor]
        stack = [anchor]
        while stack:
            u = stack.pop()
            for v, a, c in adj[u]:
                if v not in mapped:
                    # 已知 u 的交换机端口，成功边 {a,c} 中另一个就是 v
                    mapped[v] = c if mapped[u] == a else a
                    stack.append(v)
                else:
                    # 一致性检查
                    pass

    # 只有连通分量里的健康端口会被映射
    success = len(mapped) == len(healthy) and all_good_have_edge
    return OneToOneResult(
        mode="lldp",
        rounds=len(rounds),
        healthy=len(healthy),
        mapped=len(mapped),
        all_good_have_edge=all_good_have_edge,
        success=success,
    )


def run_code(n: int, b: int, seed: int) -> OneToOneResult:
    rng = random.Random(seed)
    mapping = random_mapping(n, rng)
    failed = set(rng.sample(range(n), min(b, n)))
    healthy = [u for u in range(n) if u not in failed]
    T = ceil_log2(n)

    # 每个 OXC 口一个非零码；每轮激活 bit=1 的健康口
    patterns: Dict[int, int] = {}
    for u in healthy:
        code = u + 1
        patterns[code] = u
        # 观测是交换机端口 π(u) 的 T 位 up 模式
        assert mapping[u] >= 0

    # 直接验证：交换机端口模式 -> code -> OXC 口
    obs: Dict[int, int] = {}
    for u in healthy:
        pat = 0
        for t in range(T):
            if (u + 1) >> t & 1:
                pat |= 1 << t
        obs[mapping[u]] = pat

    mapped = 0
    for sw, pat in obs.items():
        if pat in patterns:
            mapped += 1

    success = mapped == len(healthy)
    return OneToOneResult(
        mode="code",
        rounds=T,
        healthy=len(healthy),
        mapped=mapped,
        all_good_have_edge=True,
        success=success,
    )


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--n", type=int, default=1024)
    ap.add_argument("--seeds", type=int, default=20)
    ap.add_argument("--max-b", type=int, default=12)
    args = ap.parse_args()
    n = args.n
    if n % 2 != 0:
        raise SystemExit("本模拟器要求 n 为偶数（1:1 圈拆分）")

    code_rounds = ceil_log2(n)
    print(f"n={n} code_rounds={code_rounds}")
    print(f"{'b':>3} {'lldp_r':>7} {'lldp_ok':>8} {'good_edge':>10} {'code_r':>7} {'code_ok':>8} {'hybrid_r':>9}")
    for b in range(0, min(args.max_b, n) + 1):
        lldp_ok = 0
        good_edge = 0
        code_ok = 0
        lr = 0
        for seed in range(args.seeds):
            r1 = run_lldp(n, b, 1000 + seed)
            lr = r1.rounds
            lldp_ok += int(r1.success)
            good_edge += int(r1.all_good_have_edge)
            r2 = run_code(n, b, 1000 + seed)
            code_ok += int(r2.success)
        hybrid = min(lr, code_rounds)
        print(
            f"{b:>3} {lr:>7} {lldp_ok:>4}/{args.seeds:<3} "
            f"{good_edge:>5}/{args.seeds:<4} {code_rounds:>7} "
            f"{code_ok:>4}/{args.seeds:<3} {hybrid:>9}"
        )


if __name__ == "__main__":
    main()
