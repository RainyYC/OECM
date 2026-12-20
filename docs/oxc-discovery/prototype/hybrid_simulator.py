#!/usr/bin/env python3
"""
混合方案探索：编码边 + 部分码 + 部分边

模型：
- N 个 OXC 口，N 个交换机口，双射未知；
- T 轮；每轮给每个 OXC 口一个 T 位码（非零），按码位激活；
- 同一轮内，激活的健康口随机配对；双方健康时 LLDP 给出无向边；
- 每个健康交换机口的 T 位 up/down 模式 = 它的 OXC 口码；
- 解码：
  1. 如果某码在健康口中唯一，直接由模式定位；
  2. 成功 LLDP 边可把一个已定位端的映射传给另一端；
  3. 同一码类中若只剩一个未定位，按排除法定位；
  4. 迭代到不再增长。
- 成功条件：所有健康口都被定位；失效口允许 unknown。

这个模型不模拟 NETCONF/时延，只验证“码 + 边”的组合可辨识性。
"""

from __future__ import annotations

import argparse
import math
import random
from dataclasses import dataclass
from typing import Dict, List, Set, Tuple


def ceil_log2(n: int) -> int:
    return max(1, math.ceil(math.log2(n + 1)))


def random_mapping(n: int, rng: random.Random) -> List[int]:
    m = list(range(n))
    rng.shuffle(m)
    return m


def random_codes(n: int, t: int, rng: random.Random) -> List[int]:
    """给每个 OXC 口一个非零 t 位码。"""
    if t <= 0:
        return [0] * n
    codes = []
    for _ in range(n):
        c = rng.randrange(1, 1 << t)
        codes.append(c)
    return codes


def run_trial(n: int, b: int, t: int, seed: int) -> Tuple[bool, int, int]:
    rng = random.Random(seed)
    mapping = random_mapping(n, rng)
    failed: Set[int] = set(rng.sample(range(n), min(b, n)))
    healthy = [u for u in range(n) if u not in failed]
    codes = random_codes(n, t, rng)

    # 每轮：激活 code 位为 1 的口，在激活集合内随机配对
    edges: Dict[int, List[Tuple[int, int, int]]] = {u: [] for u in healthy}
    for r in range(t):
        active = [u for u in healthy if (codes[u] >> r) & 1]
        rng.shuffle(active)
        for i in range(0, len(active) - 1, 2):
            u, v = active[i], active[i + 1]
            a, c = mapping[u], mapping[v]
            edges[u].append((v, a, c))
            edges[v].append((u, c, a))

    # 码模式 -> 该码下的健康 OXC 口集合
    code_to_healthy: Dict[int, Set[int]] = {}
    for u in healthy:
        code_to_healthy.setdefault(codes[u], set()).add(u)

    # 交换机端口模式 -> 该模式对应的健康交换机端口
    pattern_to_sw: Dict[int, Set[int]] = {}
    for u in healthy:
        pattern_to_sw.setdefault(codes[u], set()).add(mapping[u])

    mapped: Dict[int, int] = {}  # OXC -> switch

    def try_resolve() -> bool:
        changed = False
        # 1) 唯一码：该码只有一个健康 OXC 口，且交换机侧只有一个该模式端口
        for code, us in code_to_healthy.items():
            if len(us) == 1 and len(pattern_to_sw.get(code, ())) == 1:
                u = next(iter(us))
                if u not in mapped:
                    mapped[u] = next(iter(pattern_to_sw[code]))
                    changed = True

        # 2) 边传播：已知一端，推出另一端
        for u in list(mapped):
            for v, a, c in edges.get(u, []):
                if v in mapped:
                    continue
                if mapped[u] == a:
                    mapped[v] = c
                    changed = True
                elif mapped[u] == c:
                    mapped[v] = a
                    changed = True

        # 3) 码类排除：同一码类只剩一个未定位，且交换机模式端口也只剩一个
        for code, us in code_to_healthy.items():
            unmapped_u = [u for u in us if u not in mapped]
            mapped_sw = {mapped[u] for u in us if u in mapped}
            remaining_sw = pattern_to_sw.get(code, set()) - mapped_sw
            if len(unmapped_u) == 1 and len(remaining_sw) == 1:
                u = unmapped_u[0]
                if u not in mapped:
                    mapped[u] = next(iter(remaining_sw))
                    changed = True
        return changed

    while try_resolve():
        pass

    success = len(mapped) == len(healthy)
    return success, len(mapped), len(healthy)


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--n", type=int, default=1024)
    ap.add_argument("--seeds", type=int, default=20)
    ap.add_argument("--max-b", type=int, default=12)
    args = ap.parse_args()
    n = args.n

    code_full = ceil_log2(n)
    print(f"n={n} full_code_rounds={code_full}")
    print(f"{'b':>3} {'min(b+1,code)':>14} {'hybrid_best_T':>14} {'ok':>8} {'saved':>6}")
    for b in range(0, min(args.max_b, n) + 1):
        best = None
        for t in range(0, code_full + 1):
            ok = 0
            for seed in range(args.seeds):
                s, _, _ = run_trial(n, b, t, 1000 + seed)
                ok += int(s)
            if ok == args.seeds:
                best = t
                break
        base = min(b + 1, code_full)
        if best is None:
            print(f"{b:>3} {base:>14} {'none':>14} {'0/'+str(args.seeds):>8} {'-':>6}")
        else:
            print(f"{b:>3} {base:>14} {best:>14} {args.seeds:>3}/{args.seeds:<3} {base-best:>6}")


if __name__ == "__main__":
    main()
