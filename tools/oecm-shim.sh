#!/usr/bin/env bash
# `oecm` 命令的**临时 shim**：把 skill 里写的 `oecm devices list` / `oecm api <path>` 映射到
# `tools/oecm-query.sh`（只读）。等 app 自己的 `oecm api` 子命令落地后，删掉本文件即可。
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
Q="$ROOT/tools/oecm-query.sh"

case "${1:-}" in
  devices)
    shift
    if [ "${1:-}" = "list" ]; then shift; fi
    exec "$Q" devices "$@"
    ;;
  api)
    shift
    [ $# -ge 1 ] || { echo '缺 path：oecm api "/api/..."' >&2; exit 2; }
    exec "$Q" get "$@"
    ;;
  *)
    echo "用法：oecm devices list [--json]  |  oecm api \"<path>\" [--json]" >&2
    exit 2
    ;;
esac
