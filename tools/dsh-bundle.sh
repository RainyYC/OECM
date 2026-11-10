#!/usr/bin/env bash
# ============================================================================
# OECM — DSH 交付包**制作**（我们这边跑；**允许联网**）
#
# 【它和 dsh-deploy.sh 的分工】
#   dsh-bundle.sh（本脚本）：装配 → 去 link → 打 tar → 校验和 → 锁版本
#   dsh-deploy.sh           ：校验和 → 解包 → 改站点层 → 起进程（**离线、不碰包管理器**）
#
# ⚠️ 为什么必须分成两个：
#   "装配"要用包管理器（`dsh plugin add` / profile 创建都会走 pnpm），
#   现场**不能**假定有网络、有 registry、有 pnpm —— 所以现场只解包。
#   本脚本内部复用 `tools/dsh-assemble.sh`（它才是装配知识的唯一出处）。
#
# 【用法】
#   tools/dsh-bundle.sh [输出目录] [选项]
#     输出目录缺省 <仓库>/.bundle-out（已 gitignore；tar 有几百 MB，**不进仓库**）
#   选项：
#     --profile <名字>            缺省 oecm
#     --keep-office-wasm          不剔除 146M 的 libreoffice wasm（缺省剔除，见下）
#     --no-tar                    只装配、不打 tar（调试用）
#
# 【关于那 146M（`@deepseek-ai+libreoffice-kit-wasm`）】
#   核实结论（与最初线索不同，见 README）：它的**真正消费者是 `office-to-pdf`**
#   （把 Office 文档转 PDF），不是 documentpreview。
#   两条事实合起来决定做法：
#     · pnpm 装的是**包声明的依赖** ⇒ 在 profile 里关 row **不等于**不下载；
#       `@deepseek-ai/dsh` 把 office-to-pdf 声明为依赖 ⇒ 正常安装路径下省不掉。
#     · 但它在我们这套里**没有任何消费者**：`office-to-pdf` 与 `documentpreview`
#       都已在封闭层里关掉，`dsh-skill-office` 也不在组合里。
#   ⇒ 做法：**从我们自己的交付包里剔除那个包目录**（不是改 DSH 的依赖声明 —— 那才是 fork），
#     并且**实测**密封组合仍能启动、面板仍能渲染真报告。
#   ⇒ 代价（如实写）：将来若要用 Office 转换/文档预览，**必须重新出包**。
#     所以要保留它就用 `--keep-office-wasm`。
# ============================================================================
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"

OUT_DIR="$ROOT/.bundle-out"
PROFILE="oecm"
KEEP_OFFICE_WASM=0
MAKE_TAR=1
while [ $# -gt 0 ]; do
  case "$1" in
    --profile) PROFILE="$2"; shift 2 ;;
    --keep-office-wasm) KEEP_OFFICE_WASM=1; shift ;;
    --no-tar) MAKE_TAR=0; shift ;;
    -*) echo "✗ 不认识的选项：$1" >&2; exit 2 ;;
    *) OUT_DIR="$1"; shift ;;
  esac
done

# 默认**探测**本机已装的 DSH 版本，而不是写死一个（写死会在版本不同的机器上直接失败：
# 2026-10-27 实测，本机 0.2.1-rc.2 而脚本钉 0.2.0-rc.2 ⇒ "找不到 dsh"）。
DSH_VERSION_EXPECTED="${DSH_VERSION_EXPECTED:-$(
  ls -d "${HOME}/.local/share/pnpm/global/5/.pnpm/@deepseek-ai+dsh@0.2."*_*/ 2>/dev/null \
    | sed -E 's|.*@deepseek-ai\+dsh@([^_]+)_.*|\1|' | sort -V | tail -1
)}"
[ -n "${DSH_VERSION_EXPECTED:-}" ] || { echo "✗ 探测不到已安装的 dsh 版本；请显式设 DSH_VERSION_EXPECTED=<版本>" >&2; exit 2; }
BUNDLE_VERSION="${BUNDLE_VERSION:-0.1.0}"
if [ -z "${DSH_BIN:-}" ]; then
  DSH_BIN="$(ls -d "${HOME}/.local/share/pnpm/global/5/.pnpm/@deepseek-ai+dsh@${DSH_VERSION_EXPECTED}_"*/node_modules/@deepseek-ai/dsh/lib/bin.js 2>/dev/null | head -1 || true)"
fi
[ -f "${DSH_BIN:-}" ] || { echo "✗ 找不到 dsh ${DSH_VERSION_EXPECTED}（可设 DSH_BIN）" >&2; exit 2; }
# ★ 必须 export：下面第 92 行要调 dsh-assemble.sh，而**它自己也会读 DSH_BIN**。
#   不 export 的话子进程看不到，它会退回"硬编码的 pnpm 全局路径"——
#   那个路径只在开发机上存在 ⇒ CI / 别的机器上会报"找不到 dsh"（exit 2）。
# DSH 的"依赖闭包"在 pnpm 全局树里（profile 自己什么都不装）—— 从 bin.js 反推它的根
DSH_GLOBAL_ROOT="$(cd "$(dirname "$DSH_BIN")/../../../../../.." && pwd)"   # …/global/5
# ★ 反推对了没有，当场验（这道网原来**只在 CI 里**）：
#   反推错会打出一个"少东西"的包，而 **tar 照样成功、校验和照样算得出来** —— 最难查的形态。
[ -d "$DSH_GLOBAL_ROOT/.pnpm" ] || {
  echo "✗ 反推出的依赖树 $DSH_GLOBAL_ROOT 里没有 .pnpm" >&2
  echo "  ⇒ DSH_BIN 必须指向 .pnpm 里的**真实路径**，不是 node_modules 里的符号链接" >&2
  exit 2
}
NODE_BIN="${NODE_BIN:-$(command -v node)}"
export DSH_BIN NODE_BIN   # ★ 赋值之后导出（放在赋值前虽然也能工作，但极易误读）

echo "▸ 仓库      = $ROOT"
echo "▸ 输出目录  = $OUT_DIR"
echo "▸ profile   = $PROFILE"
echo "▸ dsh       = $DSH_BIN（$(node "$DSH_BIN" --version)）"
echo "▸ dsh 树    = $DSH_GLOBAL_ROOT（$(du -sh "$DSH_GLOBAL_ROOT" | cut -f1)）"
echo "▸ node      = $NODE_BIN（$("$NODE_BIN" --version)，$(du -sh "$NODE_BIN" | cut -f1)）"

# ---- ⓪ 前置：OECM 侧的产物必须先构建（否则打出来的包少东西，而 tar 照样成功）----
APP_DIST="$ROOT/app/build/install/app"
PLUGIN_JARS="$ROOT/plugin-checkitem/build/plugin-jars"
if [ ! -x "$APP_DIST/bin/app" ]; then
  echo "✗ 缺少 $APP_DIST —— 先构建：" >&2
  echo "    GRADLE_USER_HOME=\$PWD/.gradle-home ./gradlew --offline :app:installDist :plugin-checkitem:pluginJars :mock-device:jar" >&2
  exit 2
fi
[ -d "$PLUGIN_JARS" ] || { echo "✗ 缺少 $PLUGIN_JARS（同样先跑上面的 gradle）" >&2; exit 2; }

STAGE="$OUT_DIR/staging"
BUNDLE_NAME="oecm-dsh-bundle-$BUNDLE_VERSION"
BUNDLE_ROOT="$STAGE/$BUNDLE_NAME"
rm -rf "$STAGE"
mkdir -p "$BUNDLE_ROOT"

# ---- ① 装配（复用 assemble：它是装配知识的唯一出处）---------------------------
# ⚠️ store/cache 指到 staging 内部：装配期允许联网，但**不要在开发机的全局 store 里留东西**。
export npm_config_store_dir="$STAGE/.build-store"
export npm_config_cache="$STAGE/.build-cache"
STAGE_HOME="$BUNDLE_ROOT/dsh-home"
"$HERE/dsh-assemble.sh" "$STAGE_HOME" 2>&1 | sed 's/^/    /'

# ---- ② ★ 把 link: 换成【实体拷贝】-------------------------------------------
# profile 的 node_modules/<pkg> 必须是真目录（不是 symlink），package.json 里不许有 link:。
PLUGIN_DIR="$ROOT/tools/dsh-spike-plugin"
NM="$STAGE_HOME/profiles/$PROFILE/node_modules"
PKG_JSON="$STAGE_HOME/profiles/$PROFILE/package.json"
PLUGIN_NAME="$(python3 -c "import json;print(json.load(open('$PLUGIN_DIR/package.json'))['name'])")"
if [ -L "$NM/$PLUGIN_NAME" ]; then
  rm "$NM/$PLUGIN_NAME"
  echo "▸ 已删除符号链接 $PLUGIN_NAME -> $(readlink "$PKG_JSON" 2>/dev/null || true)"
fi
rm -rf "$NM/$PLUGIN_NAME"
cp -a "$PLUGIN_DIR" "$NM/$PLUGIN_NAME"
# 干掉拷贝进来的 node_modules / 构建垃圾（插件是零依赖的，不需要）
rm -rf "$NM/$PLUGIN_NAME/node_modules"
python3 - "$PKG_JSON" "$PLUGIN_NAME" "$PLUGIN_DIR" <<'PY'
import json, sys
path, name = sys.argv[1], sys.argv[2]
doc = json.load(open(path, encoding="utf-8"))
deps = doc.get("dependencies") or {}
removed = [k for k, v in deps.items() if isinstance(v, str) and v.startswith("link:")]
for k in removed:
    deps.pop(k)

# ★★ 关键：`link:` 换成实体拷贝之后，还必须把插件**重新声明**进 deps 与 bundles，
#    否则 DSH 根本不会加载它 —— 现象就是"包里没有 OECM 入口"（2026-10-27 实测踩到：
#    文件在 node_modules 里躺着，但 profile 的 bundles 只列了 dsh-base / dsh-web-app）。
if removed:
    import os
    plugin_pkg = os.path.join(sys.argv[3], "package.json") if len(sys.argv) > 3 else None
    plugin_dir = json.load(open(plugin_pkg, encoding="utf-8")) if plugin_pkg and os.path.isfile(plugin_pkg) else {}
    ver = plugin_dir.get("version") or "0.0.0"
    for k in removed:
        deps[k] = ver            # 实体已在 node_modules 里，版本号只用于满足解析
    doc["dependencies"] = deps
    prof = (doc.setdefault("dsh", {}).setdefault("profile", {}))
    bundles = prof.setdefault("bundles", [])
    for k in removed:
        if k not in bundles:
            bundles.append(k)
    json.dump(doc, open(path, "w", encoding="utf-8"), ensure_ascii=False, indent=2)
    print(f"    已把 link: 依赖改为实体版本并重新登记为 bundle：{removed}")
assert not any(isinstance(v, str) and v.startswith("link:") for v in (doc.get("dependencies") or {}).values())
PY
# ③ 顺手清掉装配期的 pnpm 台账：现场不跑 pnpm，而 lock 里还记着那条**路径依赖**，
#    留着会让人以为"这包还是靠路径装起来的"（也让 deploy 的自检徒增噪音）。
rm -f "$STAGE_HOME/profiles/$PROFILE/pnpm-lock.yaml"
echo "▸ 插件已是实体拷贝，pnpm 台账已清 —— $NM/$PLUGIN_NAME"

# ---- ③ DSH 运行树（含依赖闭包）+ Node 运行时 --------------------------------
mkdir -p "$BUNDLE_ROOT/dsh" "$BUNDLE_ROOT/node/bin"
# `cp -a` 保留相对符号链接（pnpm 树内部用的是相对链接 ⇒ 整棵树可搬迁）
cp -a "$DSH_GLOBAL_ROOT/." "$BUNDLE_ROOT/dsh/"
cp -a "$NODE_BIN" "$BUNDLE_ROOT/node/bin/node"
chmod +x "$BUNDLE_ROOT/node/bin/node"

# ---- ④ 那 146M：从**我们的包**里剔除（不是改 DSH 的依赖声明）-----------------
if [ "$KEEP_OFFICE_WASM" -eq 0 ]; then
  PRUNED=0
  for d in "$BUNDLE_ROOT"/dsh/.pnpm/@deepseek-ai+libreoffice-kit-wasm@*; do
    [ -e "$d" ] || continue
    echo "▸ 剔除 $(du -sh "$d" | cut -f1)  $(basename "$d")（office-to-pdf 已在封闭层关闭）"
    rm -rf "$d"
    PRUNED=1
  done
  [ "$PRUNED" -eq 0 ] && echo "▸ （没找到 libreoffice-kit-wasm —— 上游可能改了依赖形态）"
fi

# ---- ⑤ OECM 侧（应用 + 插件 jar）--------------------------------------------
mkdir -p "$BUNDLE_ROOT/oecm"
cp -a "$ROOT/app/build/install/app/." "$BUNDLE_ROOT/oecm/app/"
mkdir -p "$BUNDLE_ROOT/oecm/plugins"
cp -a "$ROOT/plugin-checkitem/build/libs/." "$BUNDLE_ROOT/oecm/plugins/" 2>/dev/null || true
cp -a "$ROOT/plugin-checkitem/build/plugin-jars/." "$BUNDLE_ROOT/oecm/plugins/" 2>/dev/null || true
# ⚠️⚠️ `|| true` 是必要的（某些构建形态下 plugin-jars 目录可能不存在），但**必须随后核对**：
#    否则一次"目录在但空的"构建会打出一个**没有检查项实现**的包，而 tar 照样成功、
#    校验和照样算得出来 —— 现场装上后所有检查项都变 NO_IMPLEMENTATION。
#    期望值 = 基础插件 jar（build/libs）+ 每项一个 jar（build/plugin-jars），共 11 个。
EXPECTED_PLUGIN_JARS="${EXPECTED_PLUGIN_JARS:-11}"
ACTUAL_PLUGIN_JARS=$(ls -1 "$BUNDLE_ROOT/oecm/plugins"/*.jar 2>/dev/null | wc -l | tr -d ' ')
if [ "$ACTUAL_PLUGIN_JARS" -lt "$EXPECTED_PLUGIN_JARS" ]; then
  echo "✗ 包里的插件 jar 只有 $ACTUAL_PLUGIN_JARS 个（期望 $EXPECTED_PLUGIN_JARS）：" >&2
  echo "    先构建：GRADLE_USER_HOME=\$PWD/.gradle-home ./gradlew --offline :plugin-checkitem:pluginJars" >&2
  echo "    缺件的包会让现场所有检查项变成 NO_IMPLEMENTATION，且 tar/校验和都不会报错。" >&2
  exit 1
fi
echo "▸ 插件 jar = $ACTUAL_PLUGIN_JARS 个（≥ $EXPECTED_PLUGIN_JARS）"
# 判据 YAML 也必须随包：现场没有仓库，而"没有判据文件就跑不了巡检"（§15 红线 4）
cp -a "$ROOT/app/src/main/resources/checks-sample.yaml" "$BUNDLE_ROOT/oecm/checks-sample.yaml"
# 现场要改的都是**一处**：DSH 的站点层 + OECM 的 properties（模板随包，deploy 脚本按参数生成）
cat > "$BUNDLE_ROOT/oecm/app.properties.template" <<'EOF'
# 现场部署模板 —— tools/dsh-deploy.sh 会按参数生成真正的 app.properties。
# ⚠️ 只读 HTTP 面必须开着（DSH 面板就是从这里取报告的）。
# ⚠️ 键名前缀是 **oecm.**（项目改过一次名：nmlite.* → oecm.*）。
#    写错前缀不会报错，只会"配置全是空的"（插件目录空、HTTP 面没开）—— 实际踩过一次。
oecm.plugins.dir=__BUNDLE__/oecm/plugins
oecm.checks.config=__BUNDLE__/oecm/checks-sample.yaml
oecm.web.enabled=true
oecm.web.port=__WEB_PORT__
oecm.web.authFile=__DSH_HOME__/oecm-api-auth.tsv
# 设备档案（现场按真机填）：
# admission.segments=…
# devices.<id>.host=…
EOF

# ---- ⑤.5 skills：把随包的 skill 放进 DSH 的**用户级** skills 目录 -----------
# ⚠️ 为什么是 `$DSH_HOME/skills`：DSH 的 skill 发现根里有 `<DSH_HOME>/skills/<名字>/SKILL.md`
#    （见 dsh-skill-filesystem 的 roots()）。包里的 DSH 是 OSS 版、**没有 MCP**，
#    所以"让对话能查设备状态"只能靠：只读 CLI（`oecm api`）+ 这份 skill 教它怎么读。
SKILLS_SRC="$ROOT/docs/skills"
SKILLS_DST="$STAGE_HOME/skills"
if [ -d "$SKILLS_SRC" ]; then
  mkdir -p "$SKILLS_DST"
  for d in "$SKILLS_SRC"/*/; do
    [ -f "$d/SKILL.md" ] || continue
    name="$(basename "$d")"
    rm -rf "$SKILLS_DST/$name"
    mkdir -p "$SKILLS_DST/$name"
    cp -a "$d." "$SKILLS_DST/$name/"
    echo "▸ skill 已随包：$name（$SKILLS_DST/$name/SKILL.md）"
  done
else
  echo "⚠️ 没有 $SKILLS_SRC —— 包内 DSH 将不会知道怎么用 oecm api 查设备状态"
fi

# ---- ⑥ 启动器（用包里的 node + 相对路径 ⇒ 搬到哪都行）------------------------
mkdir -p "$BUNDLE_ROOT/bin"
cat > "$BUNDLE_ROOT/bin/dsh" <<'EOF'
#!/usr/bin/env bash
# 启动 DSH（用**包里**的 node 与 dsh，不依赖现场的 PATH/npm）
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# ⚠️ **不要**写 "${DSH_HOME:-...}"：用户机器上很可能已经有一个 DSH（DSH_HOME 被设过），
#    那样包内 DSH 会去**别人的 home** 找 profile —— 表现为
#    `profile "oecm" does not exist`，或者更糟：静默启动另一套 profile/插件（2026-10-27 实测）。
#    所以用**专用**变量 OECM_DSH_HOME 作为唯一逃生口，其余情况一律用包内 home。
export DSH_HOME="${OECM_DSH_HOME:-$HERE/dsh-home}"
if [ ! -d "$DSH_HOME/profiles" ]; then
  echo "✗ DSH_HOME=$DSH_HOME 下没有 profiles/ —— 这个目录不是有效的 DSH home" >&2
  exit 1
fi
exec "$HERE/node/bin/node" "$HERE/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js" "$@"
EOF
cat > "$BUNDLE_ROOT/bin/oecm" <<'EOF'
#!/usr/bin/env bash
# 启动 OECM 应用。
# ⚠️ OECM 是 **JVM** 应用（不是 Node 应用）：这里用现场/系统里的 `java`。
#    ⇒ 现场前置里有 **JRE** 这一条（交付包不含 JRE，见运维手册 §1）。
# ⚠️ 交付包**不含 mock-device**（生产分包刻意排除它）⇒ 现场只能用真机、不能用 `--mock`。
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP_HOME="${OECM_HOME:-$HERE/oecm/app}"
# ⚠️ 不要在这里硬编码主类名：项目改名过一次（com.nmlite → com.oecm），
#    硬编码的后果是"启动器指向一个不存在的类"（而这**只在真的起进程时**才暴露）。
#    ⇒ 直接用 installDist 自带的启动脚本（classpath 与主类都由构建期生成，天然跟得上改名）。
if [ -x "$APP_HOME/bin/app" ]; then
  exec "$APP_HOME/bin/app" "$@"
fi
# 退路：万一安装包形态变了（没有 bin/app），再退到显式主类（用 JAVA 指 JRE）
JAVA_BIN="${JAVA:-java}"
command -v "$JAVA_BIN" >/dev/null 2>&1 || {
  echo "✗ 找不到 java（OECM 是 JVM 应用）。请安装 JRE 17+，或用 JAVA=/path/to/java 指定。" >&2
  exit 2
}
exec "$JAVA_BIN" -cp "$APP_HOME/lib/*" com.oecm.app.MainKt "$@"
EOF
chmod +x "$BUNDLE_ROOT/bin/dsh" "$BUNDLE_ROOT/bin/oecm"

# ---- ⑦ 锁版本 + 校验和 ------------------------------------------------------
NODE_VERSION="$("$NODE_BIN" --version)"
BUILT_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
GIT_REV="$(git -C "$ROOT" rev-parse --short HEAD 2>/dev/null || echo unknown)"
# ⚠️ bash 的 true/false 不是 Python 字面量：这里转一次（上一版直接把 `true` 插进 Python 源码 ⇒ NameError）
if [ "$KEEP_OFFICE_WASM" -eq 0 ]; then OFFICE_PRUNED_PY=True; else OFFICE_PRUNED_PY=False; fi
python3 - "$BUNDLE_ROOT/manifest.json" <<PY
import json
json.dump({
  "bundle": {"name": "$BUNDLE_NAME", "version": "$BUNDLE_VERSION", "builtAt": "$BUILT_AT", "gitRev": "$GIT_REV"},
  "dsh": {"version": "$DSH_VERSION_EXPECTED", "launcher": "dsh/node_modules/@deepseek-ai/dsh/lib/bin.js"},
  "node": {"version": "$NODE_VERSION", "binary": "node/bin/node"},
  "profile": "$PROFILE",
  "officeWasmPruned": $OFFICE_PRUNED_PY,
  "why": "DSH 是预览版且产物协议没有版本兼容契约（t31 核实）⇒ 升级是受控变更；tools/dsh-spike-plugin 就是为此留的回归探针。",
}, open("$BUNDLE_ROOT/manifest.json", "w", encoding="utf-8"), ensure_ascii=False, indent=2)
PY
# 校验和：只覆盖"会变"的部分（node 的 117M 也算 —— 现场要能验完整性）
( cd "$BUNDLE_ROOT" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS )
cp "$ROOT/docs/现场部署-运维手册.md" "$BUNDLE_ROOT/" 2>/dev/null || true

echo "▸ 体积拆分："
printf "    OECM（app+插件） %s\n" "$(du -sh "$BUNDLE_ROOT/oecm" | cut -f1)"
printf "    DSH 依赖树        %s\n" "$(du -sh "$BUNDLE_ROOT/dsh" | cut -f1)"
printf "    Node 运行时       %s\n" "$(du -sh "$BUNDLE_ROOT/node" | cut -f1)"
printf "    DSH_HOME（profile）%s\n" "$(du -sh "$BUNDLE_ROOT/dsh-home" | cut -f1)"

if [ "$MAKE_TAR" -eq 1 ]; then
  TAR="$OUT_DIR/$BUNDLE_NAME.tar.gz"
  echo "▸ 打包 $TAR（几百 MB，请耐心）…"
  tar czf "$TAR" -C "$STAGE" "$BUNDLE_NAME"
  ( cd "$OUT_DIR" && sha256sum "$BUNDLE_NAME.tar.gz" > "$BUNDLE_NAME.tar.gz.sha256" )
  echo "▸ tar = $(du -h "$TAR" | cut -f1)   $(cat "$OUT_DIR/$BUNDLE_NAME.tar.gz.sha256")"

  # ========================================================================
  # ★ 交付包自检（这几条正是「搬到别处就坏」的常见形态）
  #
  # 这道网原来**只写在 CI 的 bundle.yml 里** ⇒ 本地出包永远不验，
  # 于是"本地打出来的包能用"只是因为它跑在**开发者那台机器**上。
  # 判据只能有一份：放在出包脚本里，CI 与本地共用。
  # ========================================================================
  echo "▸ 自检：校验和"
  ( cd "$OUT_DIR" && sha256sum -c "$(basename "$TAR").sha256" >/dev/null )
  echo "  ✓ 校验和一致"

  echo "▸ 自检：不许有 link: 依赖"
  if tar xzOf "$TAR" --wildcards '*/profiles/*/package.json' 2>/dev/null | grep -q 'link:'; then
    echo "✗ profile 的 package.json 里还有 link: —— 部署机上没有仓库，会断链" >&2; exit 1
  fi
  echo "  ✓ 无 link:"

  echo "▸ 自检：不许有指向本机绝对路径的符号链接"
  # $HOME 可能带正则元字符 ⇒ 用 awk 精确比较，不拼进 grep 的 pattern
  if tar tzvf "$TAR" 2>/dev/null | awk '$1 ~ /^l/ {print $NF}' | awk -v home="$HOME" '
        index($0, home) == 1 || $0 ~ /^\/home\// || $0 ~ /^\/Users\// { found = 1 } END { exit !found }'; then
    echo "✗ 包里有指向构建机绝对路径的符号链接" >&2; exit 1
  fi
  echo "  ✓ 无绝对路径符号链接"

  echo "▸ 自检：manifest 锁住的 DSH 版本"
  MF="$(tar xzOf "$TAR" --wildcards '*/manifest.json' 2>/dev/null | head -c 200000)"
  printf '%s' "$MF" | grep -q "\"$DSH_VERSION_EXPECTED\"" || {
    echo "✗ manifest 里的 DSH 版本不是 $DSH_VERSION_EXPECTED" >&2; exit 1
  }
  echo "  ✓ manifest = $DSH_VERSION_EXPECTED"
  echo "✓ 交付包自检通过"
fi
echo "✓ 出包完成：$BUNDLE_ROOT"
