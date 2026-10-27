#!/usr/bin/env bash
# ============================================================================
# OECM — 装配一个**封闭的** DSH（内部组件），供本系统使用
#
# 【为什么需要这个脚本】
#  · 封闭的前提是 **DSH_HOME 是我们自己的目录**。若用默认的 `~/.dsh`，
#    那就是"用户的 DSH"，运维/用户随时可以改它的构成 —— 封闭无从谈起。
#  · profile 里的 `cordis.yml` 由 DSH 每次启动重写，**不能**提交进仓库；
#    能提交的是 `package.json` / `cordis.patch.yml` / `pnpm-workspace.yaml` 三样。
#    本脚本负责把这三样铺到 `$DSH_HOME/profiles/<name>/`，并把我们的插件装进去。
#
# 【用法】
#   tools/dsh-assemble.sh [DSH_HOME]              # 缺省 <仓库根>/.dsh-home
#   环境变量：
#     OECM_DSH_PROFILE      profile 名（缺省 oecm）
#     OECM_API_BASE         OECM 只读 HTTP 面基址（缺省 http://127.0.0.1:3921）
#     OECM_API_TOKEN_FILE   OECM 令牌文件绝对路径（**不放令牌本体**）
#     DSH_BIN                 dsh 入口（缺省自动探测 0.2.0-rc.2 的绝对路径）
#
# 【幂等性】可重复执行：profile 已存在就复用；patch 与插件按当前仓库内容对齐。
# ============================================================================
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
PROFILE_DIR="$ROOT/tools/dsh-profile"
PLUGIN_DIR="$ROOT/tools/dsh-spike-plugin"

DSH_HOME="${1:-$ROOT/.dsh-home}"
PROFILE="${OECM_DSH_PROFILE:-oecm}"
API_BASE="${OECM_API_BASE:-http://127.0.0.1:3921}"
TOKEN_FILE="${OECM_API_TOKEN_FILE:-$DSH_HOME/oecm-api-auth.tsv}"

# ---- ⚠️ 必须钉死 launcher ----------------------------------------------------
# 本机 PATH 上的 `dsh` 是 0.1.2-rc.1（**没有** --from-default-profile），
# pnpm 全局装的才是 0.2.0-rc.2。发行里出现"用哪个 dsh"的歧义 = 装配出来的东西不可复现。
# 默认**探测**本机已装的版本，而不是写死：写死会在版本不同的机器上直接失败
# （2026-10-27 实测：本机装的是 0.2.1-rc.2，脚本钉 0.2.0-rc.2 ⇒ 装配/打包都失败）。
DSH_VERSION_EXPECTED="${DSH_VERSION_EXPECTED:-$(
  ls -d "${HOME}/.local/share/pnpm/global/5/.pnpm/@deepseek-ai+dsh@0.2."*_*/ 2>/dev/null \
    | sed -E 's|.*@deepseek-ai\+dsh@([^_]+)_.*|\1|' | sort -V | tail -1
)}"
[ -n "${DSH_VERSION_EXPECTED:-}" ] || { echo "✗ 探测不到已安装的 dsh 版本；请显式设 DSH_VERSION_EXPECTED=<版本>" >&2; exit 2; }
if [ -z "${DSH_BIN:-}" ]; then
  DSH_BIN="$(ls -d "${HOME}/.local/share/pnpm/global/5/.pnpm/@deepseek-ai+dsh@${DSH_VERSION_EXPECTED}_"*/node_modules/@deepseek-ai/dsh/lib/bin.js 2>/dev/null | head -1 || true)"
fi
if [ -z "${DSH_BIN:-}" ] || [ ! -f "$DSH_BIN" ]; then
  echo "✗ 找不到 dsh ${DSH_VERSION_EXPECTED} 的入口；请把 DSH_BIN 指到 <...>/@deepseek-ai/dsh/lib/bin.js" >&2
  exit 2
fi
GOT_VERSION="$(node "$DSH_BIN" --version 2>/dev/null | tr -d '[:space:]')"
if [ "$GOT_VERSION" != "$DSH_VERSION_EXPECTED" ]; then
  echo "✗ launcher 版本不符：期望 $DSH_VERSION_EXPECTED，实际 ${GOT_VERSION:-（读不到）}" >&2
  exit 2
fi

echo "▸ DSH_HOME   = $DSH_HOME"
echo "▸ profile    = $PROFILE"
echo "▸ dsh        = $DSH_BIN（$GOT_VERSION）"

mkdir -p "$DSH_HOME" "$DSH_HOME/store" "$DSH_HOME/pnpm-cache"
export DSH_HOME

# ---- ① profile：首次由随包 web 模板创建（bundles 的安装由 DSH 自己走 pnpm）----
if [ ! -d "$DSH_HOME/profiles/$PROFILE" ]; then
  echo "▸ 首次创建 profile（模板 web）"
  node "$DSH_BIN" "$PROFILE" --from-default-profile web --dump-config >/dev/null
else
  echo "▸ profile 已存在，复用（cordis.yml 由 DSH 自己维护，我们不碰）"
fi

# ---- ② 铺我们仓库里的三样（cordis.yml 除外：DSH 每次启动重写它）--------------
install -m 0644 "$PROFILE_DIR/package.json"       "$DSH_HOME/profiles/$PROFILE/package.json"
install -m 0644 "$PROFILE_DIR/pnpm-workspace.yaml" "$DSH_HOME/profiles/$PROFILE/pnpm-workspace.yaml"
install -m 0644 "$PROFILE_DIR/cordis.patch.yml"   "$DSH_HOME/profiles/$PROFILE/cordis.patch.yml"
echo "▸ 已铺封闭层：package.json + pnpm-workspace.yaml + cordis.patch.yml"

# ---- ③ 装我们的插件（★ 必须自带 store/cache，否则会写真实 pnpm store ⇒ EROFS）--
# ⚠️ `dsh plugin add <本地目录>` 默认往 ~/.local/share/pnpm/store 写；只读环境直接失败。
echo "▸ 安装插件：$PLUGIN_DIR"
node "$DSH_BIN" plugin --profile "$PROFILE" add "$PLUGIN_DIR" \
  --store-dir="$DSH_HOME/store" --cache-dir="$DSH_HOME/pnpm-cache" >/dev/null

# ---- ④ 站点层（home patch）：我们的插件 row + 它需要的两样配置 ----------------
# 【为什么放 home patch 而不是仓库里的 profile patch】
#   profile patch 是**封闭层**（与机器无关、可审阅、进版本控制）；
#   而 apiBase / 令牌文件路径是**本机**的东西，且 home 层在 profile 层**之后**应用
#   ⇒ 站点差异集中在这一处，不污染封闭层。
#   ⚠️ 同一层也是"封闭能被绕过"的入口（手改它就等于改构成）——见 README。
cat > "$DSH_HOME/cordis.patch.yml" <<EOF
# OECM 站点层（由 tools/dsh-assemble.sh 生成，**不要手改**；改完要重启 DSH）
# profile 层（封闭层）在此之前应用；本层只放"本机差异"。
- insert:
    - id: oecm-dsh-spike
      name: oecm-dsh-spike
      config:
        apiBase: '$API_BASE'
        # ★ 只放**令牌文件路径**：令牌本体留在 OECM 生成的 0600 文件里，
        #   由宿主进程读取（§9.2）。写了 token: 本体会被插件**启动即拒绝**。
        tokenFile: $TOKEN_FILE
EOF
echo "▸ 已写站点层：$DSH_HOME/cordis.patch.yml（apiBase=$API_BASE）"

# ---- ⑤ 自检：dump 一下合成结果，确认封闭行的状态 ------------------------------
echo "▸ 封闭层自检（应当全部 disabled，共 8 条）"
# ⚠️ 合成结果先落临时文件再解析：heredoc 会占用 stdin，
#    写成 `cmd | python3 - <<'PY'` 时 python 读到的其实是**脚本本身**
#    （自检会全 ✗，但封闭其实是好的 —— 这类"检查器自己有 bug"最难发现）。
DUMP="$(mktemp)"
trap 'rm -f "$DUMP"' EXIT
node "$DSH_BIN" --profile "$PROFILE" --dump-config >"$DUMP" 2>/dev/null
python3 - "$DUMP" <<'PY'
import re, sys
want = ["ui-plugin-manager", "ui-settings-plugins", "ui-settings-plugin-inventory",
        "plugin-manager", "tool-plugin-manager", "preset-cordis",
        # 用不上的两档（office-to-pdf 是 146M libreoffice wasm 的真正消费者）
        "office-to-pdf", "ui-sidebar-documentpreview"]
lines = open(sys.argv[1], encoding="utf-8").read().split("\n")
blocks, i = {}, 0
while i < len(lines):
    m = re.match(r'^- id: (\S+)$', lines[i])
    if m:
        j = i + 1
        while j < len(lines) and not lines[j].startswith("- id:"):
            j += 1
        blocks.setdefault(m.group(1), lines[i:j])
        i = j
    else:
        i += 1
bad = []
for w in want:
    dis = [x for x in blocks.get(w, []) if re.match(r'^  disabled: true$', x)]
    print(f"   {'✓' if dis else '✗'} {w}")
    if not dis:
        bad.append(w)
sys.exit(1 if bad else 0)
PY

cat <<EOF

✓ 装配完成。启动（⚠️ 用上面那个 dsh，别用 PATH 上的）：
    DSH_HOME=$DSH_HOME node $DSH_BIN --profile $PROFILE --port 3099 --no-open
  另：OECM 侧要先起只读 HTTP 面，面板才有报告可取（apiBase=$API_BASE）。
EOF
