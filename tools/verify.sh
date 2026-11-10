#!/usr/bin/env bash
#
# tools/verify.sh —— **快路径**验证：只跑受影响的模块，且**不会读到陈旧结果**
#
# ============================================================================
# 【为什么需要它】（实测数字见 docs/测试快路径.md）
#
# `./gradlew build --rerun-tasks` 会把全 10 个模块的**编译**也一起作废重跑，约 6 分钟。
# 它防的是「读到上一次不同代码留下的测试 XML」——本仓真被这个坑过
# （Gradle 的 UP-TO-DATE 只看输入指纹，而"上一次跑剩的 XML"不在它的输入里）。
#
# ★ 更省的等价物：先把该模块的 `build/test-results` 删掉，再跑不带 `--rerun-tasks` 的定向任务。
#   删掉旧 XML ⇒ Gradle 必须重跑该模块的测试 ⇒ 「不读陈旧结果」这条性质由构造保证，
#   而**编译缓存照常复用**（`--rerun-tasks` 会把编译也一起废掉，那部分通常是大头）。
#
# ⚠️ **不许**改成"不删也不 rerun"：那是全 UP-TO-DATE（~2 秒），看着绿其实**什么都没跑**。
#
# ⚠️ 本脚本**不动** `org.gradle.parallel=false`：那里的注释写明了理由
#   （单一 `GRADLE_USER_HOME` ⇒ 写代码可并行，跑 gradle 必须排队）。那是约束，不是开关。
# ============================================================================
#
# 用法：
#   tools/verify.sh app host          # 只跑这两个模块的测试（默认用法）
#   tools/verify.sh southbound        # 只跑一个
#   tools/verify.sh --all             # 全量（合并前用）
#   tools/verify.sh --list            # 只打印可用的模块名
#
# 退出码：0 = 全绿；1 = 有失败/有模块没跑起来/自检发现读了陈旧结果；2 = 用法错
set -euo pipefail

# ============================================================================
# 【构建锁】多个 agent 在同一个工作区跑 gradle ⇒ 互相写坏产物（真实事故 2026-10-26）
#
#   症状：`plugin-api/build/libs/plugin-api-0.1.0-P1.jar` 被两个进程同时写，
#   读到 `zip END header not found`；随之而来的是各种"假红"与
#   `NoClassDefFoundError ... $$inlined$...`（陈旧/半截 class），让人误判成代码问题。
#
#   ⚠️ 必须用 `flock --close`（**不要** `exec 9>` + 继承 fd）：
#      Gradle daemon 是**长驻进程**，它会把继承来的锁 fd 一直拿着 ⇒ 之后所有构建永久排队
#      （2026-10-27 实测：一次构建后，后续等了 15 分钟仍拿不到锁）。
#      `--close` 让子进程不继承该 fd，锁由 flock 进程本身持有到命令结束。
# ============================================================================
BUILD_LOCK="${TMPDIR:-/tmp}/oecm-build.lock"

ALL_MODULES=(
  app engine host mock-device plugin-api plugin-checkitem plugin-loader
  session southbound southbound-model
)

die() { echo "✗ $*" >&2; exit 2; }

usage() {
  sed -n '2,20p' "$0" | sed 's/^# \{0,1\}//'
}

root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"

targets=()
all=0
while [ $# -gt 0 ]; do
  case "$1" in
    --all) all=1 ;;
    --list) printf '%s\n' "${ALL_MODULES[@]}"; exit 0 ;;
    -h|--help) usage; exit 0 ;;
    -*) die "未知参数：$1（用 --help 看用法）" ;;
    *) targets+=("$1") ;;
  esac
  shift
done

if [ "$all" -eq 1 ]; then
  targets=("${ALL_MODULES[@]}")
fi
if [ ${#targets[@]} -eq 0 ]; then
  echo "✗ 没说跑哪些模块（避免「顺手全量」）。用法：" >&2
  usage >&2
  exit 2
fi

# 校验模块名（打错名字 ⇒ 报错，而不是「静默跑了 0 个模块然后绿」）
for m in "${targets[@]}"; do
  found=0
  for known in "${ALL_MODULES[@]}"; do [ "$m" = "$known" ] && found=1; done
  [ "$found" -eq 1 ] || die "没有这个模块：$m（用 --list 看可用的）"
  [ -d "$m/src" ] || die "模块目录不存在：$m"
done

# ★ 构造保证「不读陈旧结果」：删掉待跑模块的 test-results
for m in "${targets[@]}"; do
  rm -rf "$m/build/test-results/test"
done

tasks=()
for m in "${targets[@]}"; do tasks+=(":$m:test"); done

echo "▶ 快路径验证：模块 = ${targets[*]}"
echo "  （已删除这些模块的 build/test-results/test ⇒ Gradle 必须重跑测试；编译缓存照常复用）"

started_epoch=$(date +%s)
set +e
# ★ `--no-watch-fs`：关掉 Gradle 自己的文件监视。
#   理由（2026-10-13 实测）：本机 fs.inotify.max_user_instances=128，
#   在同时开着演示/探针实例时会被占满 ⇒ 测试 JVM 起不来 ⇒
#   报「IOException: User limit of inotify instances reached」⇒ 几十条【假红】。
#   ★ 这是【环境导致的假红】，与代码无关；加这个开关后同一棵树立刻全绿
#   （1293 → 实测 1357 用例 / 0 失败 / 0 跳过）。
#   ⚠️ 它只关掉 Gradle 的监视（省的是【inotify 实例】），不影响编译缓存与增量编译。
# ★ `OECM_VERIFY_RERUN=1` ⇒ 强制**真的执行**测试体（`--rerun-tasks` + `--no-build-cache`）。
#   为什么需要它：Gradle 的 `FROM-CACHE` 会把上一次的结果**原样还原**，
#   于是"全绿 + 用例数正确"可以在**一次测试体都没执行**的情况下成立
#   （本项目 2026-11-03 被外部审计指出：验证报告是 FROM-CACHE 的）。
#   日常迭代仍用默认（快）；**交付/审计前**必须跑一次 `OECM_VERIFY_RERUN=1`。
extra_args=()
if [ "${OECM_VERIFY_RERUN:-0}" = "1" ]; then
  extra_args+=(--rerun-tasks --no-build-cache)
  echo "▸ 真跑模式：--rerun-tasks --no-build-cache（编译也会重做，慢几分钟）"
fi
flock --close -w "${OECM_BUILD_LOCK_WAIT:-1800}" "$BUILD_LOCK" \
  ./gradlew --offline --no-watch-fs --console=plain "${extra_args[@]}" "${tasks[@]}"
gradle_status=$?
set -e
elapsed=$(( $(date +%s) - started_epoch ))

# ========================================================================
# 自检：没有读到陈旧结果
#
# 判据：每个待跑模块的结果 XML 里，至少有一个的 mtime 晚于本次启动
#       （我们刚刚删过该目录 ⇒ 若一个都没有，说明测试根本没跑，而「绿」来自别处）。
# ⚠️ 模块没有测试源（无 XML）是允许的：那就报「无结果」，不计入。
# ========================================================================
stale=0
reported=0
for m in "${targets[@]}"; do
  dir="$m/build/test-results/test"
  if [ ! -d "$dir" ]; then
    echo "  · $m：无测试结果（该模块没有测试任务？）"
    continue
  fi
  fresh=$(find "$dir" -name '*.xml' -newermt "@$started_epoch" | wc -l | tr -d ' ')
  total=$(find "$dir" -name '*.xml' | wc -l | tr -d ' ')
  if [ "$total" -gt 0 ] && [ "$fresh" -eq 0 ]; then
    echo "  ✗ $m：$total 个结果文件都不是本次跑的（mtime 早于本次启动）⇒ 这条「绿」来自陈旧结果" >&2
    stale=1
  fi
  reported=$((reported + 1))
done

summary=""
if command -v python3 >/dev/null 2>&1; then
  summary=$(python3 - "$started_epoch" "${targets[@]}" <<'PY'
import glob, re, sys
started = int(sys.argv[1]); mods = sys.argv[2:]
t = s = f = 0; fresh = 0
for m in mods:
    for x in glob.glob(f"{m}/build/test-results/test/*.xml"):
        c = open(x, encoding="utf-8").read()
        mm = re.search(r'tests="(\d+)" skipped="(\d+)" failures="(\d+)" errors="(\d+)"', c)
        if mm:
            t += int(mm.group(1)); s += int(mm.group(2)); f += int(mm.group(3)) + int(mm.group(4))
print(f"用例 {t} / 跳过 {s} / 失败 {f}")
PY
)
fi

# ========================================================================
# ★ Gradle 版本必须与钉住的一致（与 CI 的 bundle.yml **同一份判据**）
#
# 为什么本地也要有：CI 里那道 `gradle --version` 检查是**只活在云端**的；
# 一旦有人改了 wrapper 的 distributionUrl（或本地缓存里躺着别的版本），
# 症状是"同一棵树在两边行为不同"，而两边的日志都不提版本。
want_gradle="9.7.1"
# 版本钉在 gradlew 里（本项目**不用官方 wrapper**，见 gradlew 文件头）
have_gradle="$(sed -n 's|^GRADLE_VERSION="${OECM_GRADLE_VERSION:-\([0-9][0-9.]*\)}"|\1|p' gradlew 2>/dev/null | head -1)"
if [ "$have_gradle" != "$want_gradle" ]; then
  echo "✗ Gradle wrapper 是 ${have_gradle:-读不到}，期望 $want_gradle" >&2
  echo "  （CI 用的是同一个版本；两边不一致时'本地绿'不能代表 CI 绿）" >&2
  exit 1
fi
echo "✓ Gradle wrapper = $have_gradle"

# ========================================================================
# ★ 核对「声明数 == 执行数」（与 CI 的 bundle.yml **同一份判据**）
#
# 为什么本地也要有：这条网只在 CI 里跑过，于是出现"本地全绿、CI 红"的落差
# （2026-10-29 真实踩到：两条用例写成全限定 `@org.junit.jupiter.api.Test`，
#   CI 那版窄正则不认 ⇒ 声明 373 / 执行 375 ⇒ CI 报假失败，而本地毫无察觉）。
# 判据口径必须**一处**：完整写法（含全限定）都认。
if [ "$gradle_status" -eq 0 ] && command -v python3 >/dev/null 2>&1; then
  python3 - "${targets[@]}" <<'PY2'
import glob, re, sys
pat = re.compile(r'^\s*@(?:[A-Za-z_][\w.]*\.)?(Test|ParameterizedTest|RepeatedTest)\b', re.M)
bad = []
for m in sys.argv[1:]:
    d = sum(len(pat.findall(open(p, encoding='utf-8').read()))
            for src in (f'{m}/src/test', f'{m}/src/loaderTest')
            for p in glob.glob(src + '/**/*.kt', recursive=True))
    e = 0
    # ⚠️ 必须是 `test-results/*/*.xml`（不是 `test-results/test/*.xml`）：plugin-loader 的
    #    `src/loaderTest` 结果落在**另一个**子目录里，写窄了会把它算成"声明 107 / 执行 43"的假失败。
    for p in glob.glob(f'{m}/build/test-results/*/*.xml'):
        mm = re.search(r'tests="(\d+)"', open(p, encoding='utf-8').read())
        if mm: e += int(mm.group(1))
    mark = 'OK ' if d == e else '⚠️ '
    print(f'{mark}声明 {d} / 执行 {e}  {m}')
    if d != e: bad.append(m)
if bad:
    print(f'✗ 这些模块「声明数 ≠ 执行数」：{bad}（写了用例却没被跑，或注解写法不被计数认）', file=sys.stderr)
    sys.exit(1)
PY2
  declared_status=$?
  if [ "$declared_status" -ne 0 ]; then
    echo "✗ 声明数/执行数 核对失败" >&2
    exit 1
  fi
fi

echo "──────────────────────────────────────────────"
echo "耗时 ${elapsed}s ｜ ${summary:-（无 python3，未统计）}"
if [ "$stale" -ne 0 ]; then
  echo "✗ 自检失败：读到了陈旧结果（见上）" >&2
  exit 1
fi
if [ "$gradle_status" -ne 0 ]; then
  echo "✗ Gradle 失败（exit=$gradle_status）" >&2
  exit 1
fi
echo "✓ 全绿（结果均为本次产生）"

# ========================================================================
# ★ 用户路径清单（t88）：每条用户路径必须有一条**走真实装配**的网钉住它
#
# 为什么挂在快路径上：本会话出现过「全仓全绿而用户那条路是坏的」
#   （t86：InspectionRunner 的「在册」闸读已删空的 config.devices ⇒ 任何设备都巡检不了）
#   —— 根因不是没人写测试，而是**没有一条测试走过用户那条路**。
#   这张账让"路径没人钉 / 钉它的网被删或改名 / 表被掏空"当场变红。
#
# ⚠️ 它**不**因为"存在已知缺口（第 5 列 = no）"而红：缺口是事实，要打印出来给人看；
#    红久了就没人看了。缺口清单由检查器打印。
# ========================================================================
echo ""
if command -v python3 >/dev/null 2>&1; then
  python3 tools/user-paths-check.py
  paths_status=$?
else
  # ⚠️ 不能给 0：跳过检查 ≠ 检查通过。缺依赖时给绿，等于把"没查"伪装成"没问题"
  #    （本项目的纪律：缺依赖必须响亮失败）。python3 同时还是
  #    「声明数==执行数」与用例统计的前置，缺它这几道网都不成立。
  echo "✗ 没有 python3：用户路径清单、声明/执行计数、用例统计都无法执行" >&2
  echo "  处置：装上 python3，或明确知道这几道网本轮**没查**（那时不要宣称全绿）。" >&2
  paths_status=1
fi
if [ "$paths_status" -ne 0 ]; then
  echo "✗ 用户路径清单校验失败（见上）：路径没人钉，或钉它的网被删/改名了" >&2
  exit 1
fi
