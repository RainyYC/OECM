#!/usr/bin/env bash
# 纯 API 跑一遍巡检数据采集（不碰面板、不碰 SSH）。
#
# 用法：
#   BASE=http://127.0.0.1:3921 TOKEN_FILE=~/.oecm-api-auth.tsv DEV=dev1 HOST=10.0.0.9 \
#   PORT=8300 FINGERPRINT=SHA256:xxxx USERNAME=u PASSWORD=p tools/api-inspection-smoke.sh
#
# 覆盖：登记设备 → 写凭据 → 五步取数（含 sentry 写）→ 实时结论 → 边界（404/409/400）→ 部分数据。
# 退出码：0 = 全部符合预期；非 0 = 有断言不成立（逐条打印）。
set -uo pipefail

BASE=${BASE:?缺 BASE（例：http://127.0.0.1:3921）}
TOKEN=${TOKEN:-}
if [ -z "$TOKEN" ]; then
  TOKEN_FILE=${TOKEN_FILE:?缺 TOKEN 或 TOKEN_FILE}
  TOKEN=$(grep -v '^#' "$TOKEN_FILE" | grep -w human | head -1 | awk '{print $1}')
fi
DEV=${DEV:?缺 DEV（设备 id）}
HOST=${HOST:?缺 HOST（设备地址）}
PORT=${PORT:-8300}
FINGERPRINT=${FINGERPRINT:?缺 FINGERPRINT（SHA256:… 设备主机密钥指纹）}
USERNAME=${USERNAME:?缺 USERNAME（设备账号）}
PASSWORD=${PASSWORD:?缺 PASSWORD（设备口令）}

B=$(mktemp)
trap 'rm -f "$B"' EXIT
FAILS=0
auth=(-H "Authorization: Bearer $TOKEN")
hit() { curl -s -o "$B" -w "%{http_code}" "$@"; }
check() { # check <说明> <期望码> <实际码> [断言表达式（python，变量 d 是响应 JSON）]
  local what=$1 want=$2 got=$3 expr=${4:-}
  if [ "$got" != "$want" ]; then
    echo "  ✗ $what：期望 HTTP $want，实际 $got"
    head -c 200 "$B"; echo
    FAILS=$((FAILS + 1))
    return
  fi
  if [ -n "$expr" ]; then
    if python3 - "$expr" <<'PY'
import json, sys
try:
    d = json.load(open(sys.argv[2] if False else "/dev/stdin"))
except Exception:
    d = {}
sys.exit(0 if eval(sys.argv[1]) else 1)
PY
    then :; else
      echo "  ✗ $what：断言不成立（$expr）"
      head -c 300 "$B"; echo
      FAILS=$((FAILS + 1))
      return
    fi
  fi
  echo "  ✓ $what"
}

echo "== 1. 未登记的设备 ⇒ 404 unknown_device"
c=$(hit "${auth[@]}" "$BASE/api/inspection/conclusion?device=$DEV")
if [ "$c" = "200" ]; then
  echo "  · 设备已存在（本脚本可重复跑），跳过这一条"
else
  check "conclusion 未知设备" 404 "$c"
fi

echo "== 2. 登记设备 + 写凭据"
if [ "${c:-}" = "200" ]; then
  echo "  · 已登记，跳过"
else
  check "POST /api/devices" 200 "$(hit -X POST "${auth[@]}" -H 'Content-Type: application/json' \
    -d "{\"id\":\"$DEV\",\"host\":\"$HOST\",\"port\":\"$PORT\",\"hostKey\":\"$FINGERPRINT\"}" "$BASE/api/devices")"
fi
check "POST /api/devices/credentials" 200 "$(hit -X POST "${auth[@]}" -H 'Content-Type: application/json' \
  -d "{\"id\":\"$DEV\",\"username\":\"$USERNAME\",\"password\":\"$PASSWORD\"}" "$BASE/api/devices/credentials")"

echo "== 3. 清空后没有数据 ⇒ 409 missing_data"
hit -X DELETE "${auth[@]}" "$BASE/api/inspection/steps?device=$DEV" >/dev/null
check "conclusion 无数据" 409 "$(hit "${auth[@]}" "$BASE/api/inspection/conclusion?device=$DEV")"

echo "== 4. 五步取数"
for s in components sentry links topologies alarms; do
  check "POST step=$s" 202 "$(hit -X POST "${auth[@]}" "$BASE/api/inspection/steps?device=$DEV&step=$s")"
done

echo "== 5. 状态：五步都有 fetchedAt"
check "GET steps" 200 "$(hit "${auth[@]}" "$BASE/api/inspection/steps?device=$DEV")"
python3 - "$B" <<'PY'
import json, sys
d = json.load(open(sys.argv[1]))
missing = [s["step"] for s in d["steps"] if not s.get("fetchedAt")]
print("  fetchedAt:", {s["step"]: (s["fetchedAt"] or "-")[11:19] for s in d["steps"]})
if missing:
    print("  ✗ 这些步没有 fetchedAt：", missing)
    raise SystemExit(1)
PY
if [ $? -ne 0 ]; then FAILS=$((FAILS + 1)); else echo "  ✓ 五步 fetchedAt 齐全"; fi

echo "== 6. 实时结论（数据齐全）"
check "conclusion" 200 "$(hit "${auth[@]}" "$BASE/api/inspection/conclusion?device=$DEV")"
python3 - "$B" <<'PY'
import json, sys
d = json.load(open(sys.argv[1]))
print("  verdict:", d.get("verdict"), "| pass:", d.get("pass"), "| fail:", d.get("fail"), "| missing:", d.get("missing"))
print("  counts:", d.get("counts"))
print("  notRun:", [(n["checkId"], n["reason"]) for n in d.get("notRun", [])])
if d.get("missing"):
    print("  ✗ 数据齐全不该有 missing")
    raise SystemExit(1)
if not d.get("reports"):
    print("  ✗ 没有任何检查项结果")
    raise SystemExit(1)
PY
if [ $? -ne 0 ]; then FAILS=$((FAILS + 1)); else echo "  ✓ 结论非空且没有 missing"; fi

echo "== 7. 边界"
check "step=conclude ⇒ 400" 400 "$(hit -X POST "${auth[@]}" "$BASE/api/inspection/steps?device=$DEV&step=conclude")"
check "step=nope ⇒ 400" 400 "$(hit -X POST "${auth[@]}" "$BASE/api/inspection/steps?device=$DEV&step=nope")"
check "缺 device ⇒ 400" 400 "$(hit "${auth[@]}" "$BASE/api/inspection/steps")"
check "未知设备 ⇒ 404" 404 "$(hit "${auth[@]}" "$BASE/api/inspection/conclusion?device=NOPE-$RANDOM")"

echo "== 8. 部分数据：只采组件也能出结论，缺的类别进 notRun"
hit -X DELETE "${auth[@]}" "$BASE/api/inspection/steps?device=$DEV" >/dev/null
hit -X POST "${auth[@]}" "$BASE/api/inspection/steps?device=$DEV&step=components" >/dev/null
check "conclusion 部分数据" 200 "$(hit "${auth[@]}" "$BASE/api/inspection/conclusion?device=$DEV")"
python3 - "$B" <<'PY'
import json, sys
d = json.load(open(sys.argv[1]))
print("  missing:", d.get("missing"))
print("  notRun:", [(n["checkId"], n["reason"]) for n in d.get("notRun", [])])
if not d.get("missing"):
    print("  ✗ 只采了组件，missing 不该为空")
    raise SystemExit(1)
if not any(n["reason"] == "DATA_NOT_COLLECTED" for n in d.get("notRun", [])):
    print("  ✗ 缺数据的检查项必须记 DATA_NOT_COLLECTED（不许判成通过）")
    raise SystemExit(1)
PY
if [ $? -ne 0 ]; then FAILS=$((FAILS + 1)); else echo "  ✓ 部分数据行为正确"; fi

echo "== 9. 能力：agent 令牌读结论可以，跑取数步必须 403"
if [ -n "${AGENT_TOKEN:-}" ]; then
  check "agent 读结论" 200 "$(hit -H "Authorization: Bearer $AGENT_TOKEN" "$BASE/api/inspection/conclusion?device=$DEV")"
  check "agent 跑取数步 ⇒ 403" 403 "$(hit -X POST -H "Authorization: Bearer $AGENT_TOKEN" "$BASE/api/inspection/steps?device=$DEV&step=components")"
else
  echo "  · 未给 AGENT_TOKEN，跳过"
fi

echo
if [ "$FAILS" -eq 0 ]; then echo "全部通过"; else echo "失败 $FAILS 条"; exit 1; fi
