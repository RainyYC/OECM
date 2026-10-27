#!/usr/bin/env python3
"""把 OECM 的 JSON 响应渲染成人读摘要（认不出的形状**原样打印**，不猜、不裁）。"""
import json
import sys

raw = sys.stdin.read()
try:
    d = json.loads(raw)
except Exception:
    print(raw)
    sys.exit(0)

if isinstance(d, dict) and "devices" in d:
    ds = d["devices"]
    print("设备 %d 台：" % len(ds))
    for x in ds:
        print("  - %s  %s:%s  trust=%s  credential=%s" % (
            x.get("id"), x.get("host"), x.get("port"), x.get("trust"), x.get("credential")))
elif isinstance(d, dict) and "counts" in d:
    c = d.get("counts") or {}
    print("巡检报告（%s）" % d.get("device"))
    print("  counts: %s" % c)
    s = d.get("sentry")
    if s:
        print("  本轮哨兵: %s" % s)
    fails = [(x.get("checkId"), y.get("subject"), (y.get("actual") or "")[:70])
             for x in (d.get("reports") or []) for y in (x.get("results") or []) if y.get("status") == "FAIL"]
    print("  FAIL %d 条" % len(fails))
    for cid, subj, act in fails[:5]:
        print("    #%s %s: %s" % (cid, subj, act))
    nr = d.get("notRun") or []
    if nr:
        print("  未跑: %s" % [(y.get("checkId"), y.get("reason")) for y in nr])
elif isinstance(d, dict) and "error" in d:
    print("[%s] %s" % (d.get("error"), d.get("message")))
else:
    print(json.dumps(d, ensure_ascii=False, indent=2))
