#!/usr/bin/env bash
# ============================================================================
# OECM — DSH 交付包**现场部署**（现场跑；**必须离线**）
#
#   ⚠️⚠️ 本脚本**不碰包管理器**：没有 `pnpm`、没有 `npm`、没有 `dsh plugin`、
#      不访问 registry。它只做四件事：**校验 → 解包 → 改站点层 → （可选）起进程**。
#      （自证：`grep -nE "pnpm|npm |dsh plugin" tools/dsh-deploy.sh` 只应命中文档与这句断言）
#
# 【用法】
#   tools/dsh-deploy.sh <bundle.tar.gz> [目标目录] [选项]
#     目标目录缺省 /opt/oecm-dsh
#   选项：
#     --api-base <url>        OECM 只读 HTTP 面基址（缺省 http://127.0.0.1:8080）
#     --token-file <path>     OECM 令牌文件绝对路径（缺省 <目标>/dsh-home/oecm-api-auth.tsv）
#     --dsh-port <port>       DSH 监听端口（缺省 3001；0 = 由系统分配）
#     --web-port <port>       OECM 只读 HTTP 面端口（写进 app.properties，缺省 8080）
#     --start                 解包配置完就起 DSH（后台，日志写 <目标>/logs/dsh.log）
#     --skip-checksum         跳过校验（**不推荐**，只在传输层已有完整性保证时用）
# ============================================================================
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

TARBALL=""
TARGET="/opt/oecm-dsh"
API_BASE="http://127.0.0.1:8080"
TOKEN_FILE=""
DSH_PORT="3001"
WEB_PORT="8080"
START=0
SKIP_CHECKSUM=0
while [ $# -gt 0 ]; do
  case "$1" in
    --api-base) API_BASE="$2"; shift 2 ;;
    --token-file) TOKEN_FILE="$2"; shift 2 ;;
    --dsh-port) DSH_PORT="$2"; shift 2 ;;
    --web-port) WEB_PORT="$2"; shift 2 ;;
    --start) START=1; shift ;;
    --skip-checksum) SKIP_CHECKSUM=1; shift ;;
    -*) echo "✗ 不认识的选项：$1" >&2; exit 2 ;;
    *) if [ -z "$TARBALL" ]; then TARBALL="$1"; else TARGET="$1"; fi; shift ;;
  esac
done
[ -n "$TARBALL" ] || { sed -n '2,20p' "$0"; exit 2; }
[ -f "$TARBALL" ] || { echo "✗ 找不到交付包：$TARBALL" >&2; exit 2; }

# ---- ① 校验和 ---------------------------------------------------------------
# ⚠️ 先校验再解包：半个 tar 解出来的东西"能起来但少东西"，是最难查的形态。
if [ "$SKIP_CHECKSUM" -eq 0 ]; then
  SUM_FILE="$TARBALL.sha256"
  if [ -f "$SUM_FILE" ]; then
    echo "▸ 校验 $TARBALL"
    ( cd "$(dirname "$TARBALL")" && sha256sum -c "$(basename "$SUM_FILE")" )
  else
    echo "✗ 没有 $SUM_FILE（若确实要跳校验，请显式加 --skip-checksum）" >&2
    exit 3
  fi
fi

# ---- ② 解包 ----------------------------------------------------------------
echo "▸ 解包到 $TARGET"
mkdir -p "$TARGET" "$TARGET/logs"
tar xzf "$TARBALL" -C "$TARGET" --strip-components=1
BUNDLE_ROOT="$TARGET"
[ -f "$BUNDLE_ROOT/manifest.json" ] || { echo "✗ 解出来的目录里没有 manifest.json —— 包不对？" >&2; exit 3; }

# ---- ③ 改**站点层**（现场要改的就这一处：API 基址 + 令牌文件路径）-------------
DSH_HOME="$BUNDLE_ROOT/dsh-home"
# ⚠️ 本脚本**不许依赖 python3**：现场可能只有一个最小 JRE 镜像（实测 eclipse-temurin:21-jre
#    里就没有 python3）—— 第一版在这里直接 `command not found` 挂掉。现在只用 shell 工具。
PROFILE="$(grep -oE '"profile"[[:space:]]*:[[:space:]]*"[^"]*"' "$BUNDLE_ROOT/manifest.json" 2>/dev/null \
  | sed -E 's/.*:[[:space:]]*"([^"]*)"$/\1/' | head -1)"
[ -n "$PROFILE" ] || { echo "✗ 从 manifest.json 里读不出 profile（包不完整？）" >&2; exit 3; }
[ -n "$TOKEN_FILE" ] || TOKEN_FILE="$DSH_HOME/oecm-api-auth.tsv"
# YAML 的**单引号标量**：把内嵌的 `'` 写成 `''` 即可安全转义（纯 shell 就能做，不需要 python）
sq() { printf '%s' "$1" | sed "s/'/''/g"; }
cat > "$DSH_HOME/cordis.patch.yml" <<EOF
# OECM 站点层（由 tools/dsh-deploy.sh 生成；**改完要重启 DSH**）
# 封闭层（profile 的 cordis.patch.yml）在**这之前**应用；本层只放本机差异。
- insert:
    - id: oecm-dsh-spike
      name: oecm-dsh-spike
      config:
        apiBase: '$(sq "$API_BASE")'
        # ★ 只放**令牌文件路径**：令牌本体留在 0600 文件里由宿主进程读取（§9.2）
        tokenFile: '$(sq "$TOKEN_FILE")'
EOF
echo "    已写站点层：$DSH_HOME/cordis.patch.yml（apiBase=$API_BASE）"

# ---- ④ OECM 侧 properties（按参数生成；设备档案现场填）------------------------
PROPS="$BUNDLE_ROOT/oecm/app.properties"
if [ ! -f "$PROPS" ]; then
  sed -e "s|__BUNDLE__|$BUNDLE_ROOT|g" \
      -e "s|__DSH_HOME__|$DSH_HOME|g" \
      -e "s|__WEB_PORT__|$WEB_PORT|g" \
      "$BUNDLE_ROOT/oecm/app.properties.template" > "$PROPS"
  echo "▸ 已生成 $PROPS（⚠️ 现场还需要按真机补 devices.* / admission.* —— 见手册）"
else
  echo "▸ $PROPS 已存在，保留不动（避免覆盖现场配置）"
fi

# ---- ⑤ 自证：解包目录里不许有 link:、不许有指向仓库的符号链接 -------------------
echo "▸ 自检：link: / 指向仓库的符号链接"
# ⚠️ 排除 `*.md`：手册正文里会把这个字面量作为"要查什么"写出来，那不是路径依赖。
if grep -rIl "link:" "$BUNDLE_ROOT" --exclude-dir=node_modules --exclude-dir=.pnpm --exclude='*.md' 2>/dev/null | grep -v SHA256SUMS | head -5 | grep . ; then
  echo "  ⚠️ 上面这些文件里出现 link:（请人工确认是不是路径依赖）"
else
  echo "  ✓ 没有 link:"
fi
LINKED=$(find "$BUNDLE_ROOT" -type l -lname '*NMLite*' 2>/dev/null | head -3)
[ -z "$LINKED" ] && echo "  ✓ 没有指向仓库的符号链接" || echo "  ⚠️ 有指向仓库的链接：$LINKED"

# ---- ⑥ 起进程（可选）--------------------------------------------------------
cat <<EOF

✓ 部署完成：$BUNDLE_ROOT
  DSH   ：DSH_HOME=$DSH_HOME  $BUNDLE_ROOT/bin/dsh --profile $PROFILE --port $DSH_PORT --no-open
  OECM  ：$BUNDLE_ROOT/bin/oecm --config=$PROPS serve --check=<设备id> --wait-millis=0
  日志  ：$BUNDLE_ROOT/logs/
EOF
if [ "$START" -eq 1 ]; then
  mkdir -p "$BUNDLE_ROOT/logs"
  DSH_HOME="$DSH_HOME" nohup "$BUNDLE_ROOT/bin/dsh" --profile "$PROFILE" --port "$DSH_PORT" --no-open \
    > "$BUNDLE_ROOT/logs/dsh.log" 2>&1 &
  echo "▸ 已后台启动 DSH（pid $!）；日志：$BUNDLE_ROOT/logs/dsh.log"
fi
