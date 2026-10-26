#!/usr/bin/env bash
# 重编并投放 OECM 插件 jar。
#
# ⚠️ 为什么需要这个脚本（2026-10-23 的真实事故）：
#   `CheckResult` 加了一个字段（构造签名变化）后，我只替换了 `build/plugin-jars/*.jar`（8 个），
#   漏掉了 `build/libs/oecm-plugin-checkitem-*.jar`（base 插件，**#3 输入光功率的载体**），
#   于是运行中是"新引擎 + 旧插件"⇒ `NoSuchMethodError`。
#   症状极具欺骗性：**只有一项挂，其余全绿**，看起来像"某项的 bug"，其实是部署漏了一步。
#
# 铁律：**plugin-api / southbound-model 里的数据类一旦改字段（构造签名变化），
#        所有插件 jar 必须重编并整体替换**——不能只替一部分。
#
# 插件 jar 有 **9 个**，分两处产出：
#   ① module/build/plugin-jars/*.jar  —— 每项一个（8 个）
#   ② module/build/libs/*.jar         —— base 插件（1 个）
#
# ⚠️ 第二条事故（2026-10-26）：本脚本曾经**默认投放**，而后端有 `PluginsDirectoryWatcher`，
#    会把新 jar **热装载**进**旧版本引擎**的 JVM ⇒ 插件用新 API、引擎是旧的 ⇒ `NoSuchMethodError`。
#    ⇒ 后端在跑时，默认**拒绝投放**（必须 --restart，或显式 --allow-hot 并自担风险）。
#
# 用法：
#   tools/deploy-plugins.sh --dry-run    # 只重编 + 列出将投放的文件，不写盘
#   tools/deploy-plugins.sh --restart    # 投放后按 ss 取 pid 重启后端（推荐：配合新引擎一起换）
#   tools/deploy-plugins.sh --allow-hot  # 后端在跑时也投放（危险：热装载可能与引擎不匹配）
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEST="$ROOT/.dsh-home/oecm-plugins"
CONFIG="$ROOT/.dsh-home/oecm.properties"
PORT="${OECM_PORT:-3921}"
GRADLE_USER_HOME="$ROOT/.gradle-home"
export GRADLE_USER_HOME

DRY_RUN=0; RESTART=0; ALLOW_HOT=0
for a in "$@"; do
  case "$a" in
    --dry-run)   DRY_RUN=1 ;;
    --restart)   RESTART=1 ;;
    --allow-hot) ALLOW_HOT=1 ;;
    *) echo "未知参数：$a（可用 --dry-run / --restart / --allow-hot）" >&2; exit 2 ;;
  esac
done

# 期望投放的 jar 数（8 + 1）。新增/删除插件项时**必须同步改这个数**，
# 否则「少投了一个」会被静默放过 —— 这正是当初事故的形态。
EXPECTED=11

# 与 verify.sh 共用一把构建锁：同一工作区禁止并行 gradle（会把 jar 写坏，见 verify.sh 头注）
BUILD_LOCK="${TMPDIR:-/tmp}/oecm-build.lock"
exec 9>"$BUILD_LOCK"
if ! flock -w "${OECM_BUILD_LOCK_WAIT:-1800}" 9; then
  echo "等构建锁超时：另有进程正在构建同一工作区" >&2
  exit 1
fi

START=$(date +%s)
say() { printf '  %s\n' "$*"; }

[ -d "$ROOT/plugin-checkitem" ] || { echo "找不到 plugin-checkitem 模块：$ROOT" >&2; exit 1; }
mkdir -p "$DEST"

echo "① 重编插件 jar"
"$ROOT/gradlew" --offline -q :plugin-checkitem:pluginJars :plugin-checkitem:jar

echo "② 收集产物（两处）"
mapfile -t JARS < <(
  { ls -1 "$ROOT"/plugin-checkitem/build/plugin-jars/*.jar 2>/dev/null || true
    ls -1 "$ROOT"/plugin-checkitem/build/libs/*.jar 2>/dev/null || true
  } | sort -u
)
say "产出 ${#JARS[@]} 个 jar"
[ "${#JARS[@]}" -eq "$EXPECTED" ] || {
  echo "产出数不等于期望（${#JARS[@]} != $EXPECTED）——若有插件增删，请同步脚本里的 EXPECTED" >&2
  printf '  实际：%s\n' "${JARS[@]##*/}" >&2
  exit 1
}

RUNNING_PID=$(ss -ltnp 2>/dev/null | grep ":${PORT} " | sed -n 's/.*pid=\([0-9]*\).*/\1/p' | head -1 || true)
if [ -n "${RUNNING_PID:-}" ] && [ "$RESTART" -eq 0 ] && [ "$ALLOW_HOT" -eq 0 ]; then
  echo "拒绝投放：后端正在运行（pid=$RUNNING_PID），而它会热装载插件目录 ——" >&2
  echo "  热装载的新插件可能与当前引擎版本不匹配（2026-10-26 的 NoSuchMethodError 就是这么来的）。" >&2
  echo "  请用 --restart（推荐：连同新引擎一起换），或显式 --allow-hot 自担风险。" >&2
  exit 1
fi
if [ "$DRY_RUN" -eq 1 ]; then
  echo "③ [dry-run] 将投放 ${#JARS[@]} 个 jar，不写盘"
  printf '  %s\n' "${JARS[@]##*/}"
  echo "完成（dry-run，耗时 $(( $(date +%s) - START ))s）"
  exit 0
fi

echo "③ 投放（整体替换）"
for j in "${JARS[@]}"; do
  cp -f "$j" "$DEST/"
  say "$(basename "$j")"
done

echo "④ 校验：数量与新鲜度"
DEPLOYED=$(ls -1 "$DEST"/*.jar 2>/dev/null | wc -l | tr -d ' ')
[ "$DEPLOYED" -ge "$EXPECTED" ] || { echo "部署目录只有 $DEPLOYED 个 jar（期望 ≥ $EXPECTED）" >&2; exit 1; }
STALE=0
for f in "$DEST"/*.jar; do
  [ "$(stat -c %Y "$f")" -ge "$START" ] || { echo "  ⚠️ 未更新：$(basename "$f")" >&2; STALE=$((STALE+1)); }
done
if [ "$STALE" -ne 0 ]; then
  echo "有 $STALE 个 jar 不是本次投放的 —— 拒绝当作部署成功" >&2
  exit 1
fi
say "部署目录 $DEPLOYED 个 jar，全部为本次投放"

if [ "$RESTART" -eq 1 ]; then
  echo "⑤ 重启后端（pid 从 ss 取，不用 pkill）"
  APP_LOG_BEFORE=$(stat -c%s /tmp/d-app.log 2>/dev/null || echo 0)
  PID=$(ss -ltnp 2>/dev/null | grep ":${PORT} " | sed -n 's/.*pid=\([0-9]*\).*/\1/p' | head -1 || true)
  if [ -n "${PID:-}" ]; then
    say "停止旧进程 pid=$PID"
    kill "$PID"
    for _ in $(seq 1 20); do ss -ltn 2>/dev/null | grep -q ":${PORT} " || break; sleep 0.5; done
  fi
  setsid nohup "$ROOT/app/build/install/app/bin/app" --config="$CONFIG" serve \
    > /tmp/d-app.log 2>&1 &
  for _ in $(seq 1 40); do ss -ltn 2>/dev/null | grep -q ":${PORT} " && break; sleep 0.5; done
  ss -ltn 2>/dev/null | grep -q ":${PORT} " || { echo "后端没有起来，看 /tmp/d-app.log" >&2; exit 1; }
  say "后端 $PORT 已就绪"
  # ⚠️ 只看**本次启动之后**追加的日志：日志是追加写的，整文件 grep 会把历史上那次
  #    NoSuchMethodError（2026-10-23）也算进来，造成"部署失败"的误报。
  #    另外必须加 -a：日志里混有二进制片段时 grep 会直接放弃（早前就因此漏报过）。
  if tail -c +"$((APP_LOG_BEFORE + 1))" /tmp/d-app.log 2>/dev/null | grep -aqE "NoClassDefFoundError|NoSuchMethodError"; then
    echo "本次启动后的日志里有类链接错误 —— 仍可能是 jar 不匹配" >&2
    exit 1
  fi
fi

echo "完成（耗时 $(( $(date +%s) - START ))s）"
