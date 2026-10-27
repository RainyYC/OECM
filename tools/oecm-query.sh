#!/usr/bin/env bash
# oecm-query.sh —— **只读**查询运行中的 OECM（给 DSH 里的对话/脚本用）
#
# 设计上只有 GET：没有 --method / --data 参数。这个工具的存在意义是"让模型/同事能看"，
# 不是"让模型能写"。即便它拿到 human 令牌也发不出写请求 —— 纵深防御。
#
# 用法：
#   tools/oecm-query.sh devices                    # 人读摘要：设备清单
#   tools/oecm-query.sh devices --json             # 原样 JSON
#   tools/oecm-query.sh get "/api/inspection-report?id=1"          # 人读摘要
#   tools/oecm-query.sh get "/api/inspection-report?id=1" --json   # 原样 JSON
#   tools/oecm-query.sh get "/api/inspection/progress?device=1" --json
#
# 退出码：
#   0  成功（**包括** 404 no_report —— "没有报告"是有效答案，不是错误）
#   1  配置/令牌问题
#   2  参数错误
#   7  连不上 OECM（服务没起 / 端口不对）
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BASE="${OECM_BASE:-http://127.0.0.1:3921}"
AUTH_FILE="${OECM_AUTH_FILE:-$ROOT/.dsh-home/oecm-api-auth.tsv}"

usage() { sed -n '2,20p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; }

# 令牌：优先 agent（机器身份的能力上限天然只读），没有才退 human 并警告
pick_token() {
  local t
  t=$(awk '$3=="agent"{print $1; exit}' "$AUTH_FILE" 2>/dev/null || true)
  if [ -n "$t" ]; then printf '%s' "$t"; return 0; fi
  t=$(awk '$3=="human"{print $1; exit}' "$AUTH_FILE" 2>/dev/null || true)
  if [ -n "$t" ]; then
    echo "⚠️ 令牌文件里没有 source=agent 的行，改用 human 令牌（本工具只发 GET，写不出去）" >&2
    printf '%s' "$t"; return 0
  fi
  echo "在 $AUTH_FILE 里找不到可用令牌（需要 source=agent 或 human）" >&2
  return 1
}

do_get() { # do_get <path> <json?>
  local path="$1" json="${2:-0}" token body code
  token=$(pick_token) || exit 1
  local tmp; tmp=$(mktemp)
  code=$(curl -sS -o "$tmp" -w '%{http_code}' -H "Authorization: Bearer $token" "$BASE$path" 2>/dev/null) || {
    echo "连不上 OECM（$BASE）：服务没起，还是端口不对？" >&2
    rm -f "$tmp"; exit 7
  }
  body=$(cat "$tmp"); rm -f "$tmp"

  case "$code" in
    401) echo "令牌无效（401）：文件可能改了但进程没重启？" >&2; echo "$body"; exit 1 ;;
    403) echo "令牌没有这项能力（403）：换个权限足够的身份；本工具仍只发 GET" >&2; echo "$body"; exit 1 ;;
  esac

  if [ "$json" = "1" ]; then
    printf '%s\n' "$body"; exit 0
  fi

  # 人读摘要交给独立脚本（认不出的形状原样打印；不猜、不裁）
  printf '%s' "$body" | python3 "$ROOT/tools/oecm-query-summarize.py"
  exit 0
}

cmd="${1:-}"; shift || true
JSON=0
case "${1:-}" in --json) JSON=1; shift ;; esac

case "$cmd" in
  devices) do_get "/api/devices" "$JSON" ;;
  get)     [ $# -ge 1 ] || { echo "缺 path：oecm-query.sh get \"/api/...\"" >&2; exit 2; }
           do_get "$1" "$JSON" ;;
  help|--help|-h|"") usage ;;
  *) echo "未知子命令：$cmd（可用 devices / get / help）" >&2; exit 2 ;;
esac
