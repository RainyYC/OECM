#!/usr/bin/env python3
"""
OXC 组级连纤发现：抽象模型 / 算法原型

不模拟 NETCONF、不模拟自环五元组；只验证：
- 2 个 OXC 口一组的组级拓扑
- 每组对应 1 或 2 个 spine 子口
- 随机端口/链路失效
- 非零组码（T = ceil(log2(G+1))）能否恢复所有“仍可检”的组和子口
- 是否出现误检

运行：
    python3 group_discovery_model.py --demo
    python3 group_discovery_model.py --groups 512 --seeds 100 --fail 0.1
"""

from __future__ import annotations

import argparse
import math
import random
from dataclasses import dataclass, field
from typing import Dict, List, Set, Tuple


@dataclass
class Port:
    pid: int
    oxc: str
    index: int
    group: int
    healthy: bool = True


@dataclass
class Subport:
    sid: int
    spine: str
    name: str
    group: int


@dataclass
class Group:
    gid: int
    ports: List[Port] = field(default_factory=list)
    subports: List[Subport] = field(default_factory=list)


class Model:
    def __init__(self, groups: int, seed: int, fail_port: float, fail_link: float):
        self.rng = random.Random(seed)
        self.groups: List[Group] = []
        self.ports: List[Port] = []
        self.subports: List[Subport] = []
        self.links: Dict[Tuple[int, int], bool] = {}
        self._build(groups, fail_port, fail_link)

    def _build(self, n_groups: int, fail_port: float, fail_link: float) -> None:
        pid = 0
        sid = 0
        spines = ["spine-159", "spine-161", "spine-163", "spine-165"]
        for gid in range(n_groups):
            # 每组 2 个 OXC 口；用两个 OXC 机框表示，和实测的 155/156 类似
            oxc_a = f"oxc-{2 * (gid // 256) + 1}"
            oxc_b = f"oxc-{2 * (gid // 256) + 2}"
            index = gid % 256 + 1
            g = Group(gid)
            for oxc in (oxc_a, oxc_b):
                p = Port(pid=pid, oxc=oxc, index=index, group=gid)
                p.healthy = self.rng.random() >= fail_port
                g.ports.append(p)
                self.ports.append(p)
                pid += 1

            # 1 或 2 个子口；同一台 spine
            n_sub = 1 if self.rng.random() < 0.73 else 2
            spine = self.rng.choice(spines)
            base = 1 + (gid * 2) % 120
            for k in range(n_sub):
                sp = Subport(sid=sid, spine=spine, name=f"800GUB1/0/{base + k}:{1 + (gid % 2)}", group=gid)
                g.subports.append(sp)
                self.subports.append(sp)
                sid += 1

            # 默认两个端口都连到组内全部子口；链路失效可以造成部分可见
            for p in g.ports:
                for sp in g.subports:
                    self.links[(p.pid, sp.sid)] = (
                        p.healthy and self.rng.random() >= fail_link
                    )
            self.groups.append(g)

    def self_loop(self, port: Port) -> Set[int]:
        """逻辑自环：返回该端口能让哪些子口 up。"""
        if not port.healthy:
            return set()
        return {sp.sid for sp in self.groups[port.group].subports if self.links.get((port.pid, sp.sid), False)}

    def activate_group(self, g: Group) -> Set[int]:
        up: Set[int] = set()
        for p in g.ports:
            up |= self.self_loop(p)
        return up

    def true_subports(self, g: Group) -> Set[int]:
        """组内仍至少有一条健康链路的子口。"""
        out: Set[int] = set()
        for sp in g.subports:
            if any(p.healthy and self.links.get((p.pid, sp.sid), False) for p in g.ports):
                out.add(sp.sid)
        return out


def code_bits(n_groups: int) -> int:
    return max(1, math.ceil(math.log2(n_groups + 1)))


def run(groups: int, seed: int, fail_port: float, fail_link: float, verbose: bool = False):
    model = Model(groups, seed, fail_port, fail_link)
    T = code_bits(groups)
    codes = {g.gid: g.gid + 1 for g in model.groups}  # 1..G，非零且唯一

    # 每个子口的 T 位观测
    obs: Dict[int, List[int]] = {sp.sid: [0] * T for sp in model.subports}

    for t in range(T):
        active_gids = {g.gid for g in model.groups if (codes[g.gid] >> t) & 1}
        up: Set[int] = set()
        for gid in active_gids:
            up |= model.activate_group(model.groups[gid])
        for sid in up:
            obs[sid][t] = 1

    code_to_group = {codes[g.gid]: g.gid for g in model.groups}
    decoded: Dict[int, int] = {}
    unknown: Set[int] = set()
    for sp in model.subports:
        pattern = tuple(obs[sp.sid])
        if not any(pattern):
            continue
        value = sum(bit << i for i, bit in enumerate(pattern))
        gid = code_to_group.get(value)
        if gid is None:
            unknown.add(sp.sid)
        else:
            decoded[sp.sid] = gid

    true: Dict[int, Set[int]] = {g.gid: model.true_subports(g) for g in model.groups}
    true_sids = {sid for sids in true.values() for sid in sids}
    decoded_sids = set(decoded)

    false_pos = decoded_sids - true_sids
    missing = true_sids - decoded_sids
    wrong_group = {
        sid for sid, gid in decoded.items()
        if sid in true_sids and gid != model.subports[sid].group
    }
    detectable_groups = {gid for gid, sids in true.items() if sids}
    decoded_groups = {gid for gid in decoded.values()}
    missing_groups = detectable_groups - decoded_groups

    ok = not false_pos and not missing and not wrong_group and not missing_groups

    if verbose:
        print(f"groups={groups} seed={seed} T={T} fail_port={fail_port} fail_link={fail_link}")
        print(f"ports={len(model.ports)} subports={len(model.subports)}")
        print(f"detectable_subports={len(true_sids)} decoded={len(decoded_sids)}")
        print(f"missing={len(missing)} false_pos={len(false_pos)} wrong_group={len(wrong_group)} missing_groups={len(missing_groups)}")
        print(f"ok={ok}")
        for g in model.groups[:3]:
            print(f"  group {g.gid}: ports={[(p.oxc,p.index,p.healthy) for p in g.ports]} true={sorted(true[g.gid])}")

    return {
        "ok": ok,
        "T": T,
        "true": len(true_sids),
        "decoded": len(decoded_sids),
        "missing": len(missing),
        "false_pos": len(false_pos),
        "wrong_group": len(wrong_group),
        "missing_groups": len(missing_groups),
    }


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--groups", type=int, default=512, help="组数；512 组对应 1024 个 OXC 口")
    ap.add_argument("--seeds", type=int, default=50)
    ap.add_argument("--fail", type=float, default=0.1, help="端口失效率")
    ap.add_argument("--fail-link", type=float, default=0.05, help="链路失效率")
    ap.add_argument("--demo", action="store_true")
    args = ap.parse_args()

    if args.demo:
        run(args.groups, 12345, args.fail, args.fail_link, verbose=True)
        return

    total = 0
    bad = 0
    missing = 0
    fp = 0
    T = None
    for seed in range(args.seeds):
        r = run(args.groups, seed, args.fail, args.fail_link)
        total += 1
        T = r["T"]
        missing += r["missing"]
        fp += r["false_pos"]
        if not r["ok"]:
            bad += 1
            print("FAIL", seed, r)

    print(f"groups={args.groups} T={T} seeds={total} fail_port={args.fail} fail_link={args.fail_link}")
    print(f"all_detectable_recovered={total - bad}/{total} false_pos_total={fp} missing_subports_total={missing}")


if __name__ == "__main__":
    main()
