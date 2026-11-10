#!/usr/bin/env bash
# 全程无 DSH 面板的端到端脚本：加设备 → 配凭据 → 触发巡检 → 轮询进度 → 取报告 → 删设备
#
# 用途：给"只调接口、不碰面板"的测试/集成场景。所有步骤都只走 HTTP。
#
# 用法：
#   tools/headless-e2e.sh --id DEV-1 --host 127.10.0.14 --port 8300 \
#                         --user oecm --password '<口令>' [--keep]
#
# 令牌：默认从 `oecm-api-auth.tsv` 里挑**人类**那一行（`source=human`）。
#   ⚠️ 机器身份（agent）**不能**做设备管理：`ApiCapability.ceilingOf(AGENT)` 里没有
#      `device.manage` / `device.credential.write`，这是能力上限写死的，不是流程约定。
#   ⚠️ 令牌文件改完**需要重启 OECM 进程**才生效（文件头自己写着）。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BASE="${OECM_BASE:-http://127.0.0.1:3921}"
AUTH_FILE="${OECM_AUTH_FILE:-$ROOT/.dsh-home/oecm-api-auth.tsv}"
DEV_ID=""; DEV_HOST=""; DEV_PORT="8300"; DEV_USER=""; DEV_PASS=""; KEEP=0; PASS_FROM_ARGV=0
POLL_SECS="${POLL_SECS:-3}"; POLL_MAX="${POLL_MAX:-240}"   # 240×3s = 12 分钟上限（272 口串行 ~5.4 分钟）

while [ $# -gt 0 ]; do
  case "$1" in
    --id)       DEV_ID="$2"; shift 2 ;;
    --host)     DEV_HOST="$2"; shift 2 ;;
    --port)     DEV_PORT="$2"; shift 2 ;;
    --user)     DEV_USER="$2"; shift 2 ;;
    # ⚠️ 口令走命令行会出现在 `ps` 里（同机任意用户可见）。优先用环境变量：
    #      OECM_DEVICE_PASSWORD='…' tools/headless-e2e.sh --id … --host …
    #    `--password` 仍保留（兼容既有脚本），但会告警。
    --password) DEV_PASS="$2"; PASS_FROM_ARGV=1; shift 2 ;;
    --keep)     KEEP=1; shift ;;
    *) echo "未知参数：$1" >&2; exit 2 ;;
  esac
done
# ★ 环境变量优先于命令行（命令行会把口令暴露在进程列表里）
if [ -n "${OECM_DEVICE_PASSWORD:-}" ]; then DEV_PASS="$OECM_DEVICE_PASSWORD"; PASS_FROM_ARGV=0; fi
if [ "${PASS_FROM_ARGV:-0}" -eq 1 ]; then
  echo "⚠️ 口令来自命令行参数：同机其它用户可通过 ps 看到。建议改用 OECM_DEVICE_PASSWORD 环境变量。" >&2
fi
[ -n "$DEV_ID" ] && [ -n "$DEV_HOST" ] && [ -n "$DEV_USER" ] && [ -n "$DEV_PASS" ] || {
  echo "缺少必填参数（--id/--host/--user/--password）" >&2; exit 2; }

# ---- 取令牌：挑 source=human 那一行（格式 `<token> <userId> <source> [caps]`）----
TOKEN=$(awk '$3=="human"{print $1; exit}' "$AUTH_FILE" 2>/dev/null || true)
[ -n "$TOKEN" ] || { echo "在 $AUTH_FILE 里找不到 source=human 的令牌" >&2; exit 1; }

api() { # api METHOD PATH [BODY]
  local m="$1" p="$2" b="${3:-}"
  if [ -n "$b" ]; then
    curl -sS -X "$m" -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
      --data-binary "$b" "$BASE$p"
  else
    curl -sS -X "$m" -H "Authorization: Bearer $TOKEN" "$BASE$p"
  fi
}
jget() { python3 -c "import json,sys;d=json.load(sys.stdin);print(d.get('$1',''))" 2>/dev/null || true; }

echo "① 取对端指纹（无状态探测，不落库）"
FP=$(api POST /api/devices/trust/probe-host "{\"host\":\"$DEV_HOST\",\"port\":\"$DEV_PORT\"}" | jget fingerprint)
[ -n "$FP" ] || { echo "  取指纹失败" >&2; exit 1; }
echo "   $FP"

echo "② 建设备（带 hostKey ⇒ 直接 CONFIRMED，不需要二次确认）"
CREATED=$(api POST /api/devices "{\"id\":\"$DEV_ID\",\"host\":\"$DEV_HOST\",\"port\":\"$DEV_PORT\",\"hostKey\":\"$FP\"}")
echo "   $CREATED"
case "$CREATED" in *PENDING_TRUST*) echo "   ⚠️ 仍是 PENDING_TRUST（指纹没被接受）" >&2; exit 1 ;; esac

echo "③ 写凭据（必须先有信任锚，否则会被拒——这是 fail-closed，不是 bug）"
CRED=$(api POST /api/devices/credentials "{\"id\":\"$DEV_ID\",\"username\":\"$DEV_USER\",\"password\":\"$DEV_PASS\"}")
echo "   $CRED"
case "$CRED" in *stored*false*) echo "   凭据未落库" >&2; exit 1 ;; esac

echo "④ 触发巡检（**会写设备**：巡检含一次哨兵检测下发）"
TRIG=$(api POST /api/inspection/triggers "{\"device\":\"$DEV_ID\"}")
echo "   $TRIG"
JOB=$(echo "$TRIG" | jget requestId)
[ -n "$JOB" ] || { echo "   触发失败" >&2; exit 1; }

echo "⑤ 轮询进度（每 ${POLL_SECS}s；哨兵阶段会给出 settled/total/etaMs）"
FINAL=""
for _ in $(seq 1 "$POLL_MAX"); do
  S=$(api GET "/api/inspection/progress?device=$DEV_ID")
  P=$(echo "$S" | python3 -c "
import json,sys
d=json.load(sys.stdin); s=d.get('sentry') or {}; p=s.get('progress') or {}
print('%s/%s %s %s' % (d.get('doneSteps'), d.get('totalSteps'), d.get('currentStep'), json.dumps(p) if p else '-'))
" 2>/dev/null || echo "?")
  echo "   $P"
  case "$S" in *'"state":"SUCCESS"'*|*'"state":"FAILED"'*|*'"state":"CANCELLED"'*) FINAL="$S"; break ;; esac
  sleep "$POLL_SECS"
done
[ -n "$FINAL" ] || { echo "   轮询超时（${POLL_MAX}×${POLL_SECS}s）" >&2; exit 1; }
case "$FINAL" in *'"state":"SUCCESS"'*) echo "   巡检 SUCCESS" ;; *) echo "   巡检终态：$FINAL" >&2; exit 1 ;; esac

echo "⑥ 取报告并打印结论分布"
api GET "/api/inspection-report?id=$DEV_ID" | python3 -c "
import json,sys
from collections import Counter
d=json.load(sys.stdin); r=d.get('report',d)
print('   counts =', r.get('counts'))
print('   sentry =', json.dumps(r.get('sentry'), ensure_ascii=False))
c=Counter()
for x in (r.get('reports') or []):
    for y in (x.get('results') or []):
        c[y.get('status')] += 1
print('   结论分布 =', dict(c))
src=Counter()
for x in (r.get('reports') or []):
    if x.get('checkId')=='9':
        for y in (x.get('results') or []): src[str(y.get('source'))] += 1
if src: print('   #9 来源 =', dict(src))
fails=[(x.get('checkId'),y.get('subject'),(y.get('actual') or '')[:60])
       for x in (r.get('reports') or []) for y in (x.get('results') or []) if y.get('status')=='FAIL']
for f in fails[:5]: print('   FAIL:', f)
"

if [ "$KEEP" -eq 0 ]; then
  echo "⑦ 删设备（含凭据；报告保留）"
  echo "   $(api DELETE "/api/devices?id=$DEV_ID")"
else
  echo "⑦ 保留设备（--keep）"
fi
echo "完成"
