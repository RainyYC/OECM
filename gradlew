#!/usr/bin/env bash
# ============================================================================
# NMLite gradlew — 包装脚本
# ----------------------------------------------------------------------------
# 为什么需要这个脚本（而不是 Gradle 官方 gradlew）：
#
# 1) 本机 ~/.gradle 是【只读文件系统】。Gradle 无法在其中创建锁文件，报出
#    极具误导性的错误：
#        Failed to load native library 'libnative-platform.so' for Linux amd64
#    真实原因是 <GRADLE_USER_HOME>/native/<hash>/linux-amd64/*.so.lock 写不进去。
#    GRADLE_USER_HOME 必须在 Gradle JVM 启动【之前】确定，写不进
#    gradle.properties（那里的 systemProp.* 已经太晚），所以只能在此设置。
#
# 2) 委托给【已缓存的 Gradle 发行版】，避免每次构建重新下载分发包。
#
# 缓存目录规则（GRADLE_USER_HOME）：
#   - 若调用者已设置 GRADLE_USER_HOME -> 尊重它（便于 CI / 换机器覆盖）
#   - 否则 -> 落到工作区内 .gradle-home
#
# ⚠️ 工作区内 Gradle 缓存是全体成员共享的：两个 gradle 进程同时跑会争抢同一
#    文件锁。构建必须串行化——写代码可以并行，跑构建必须排队。
# ============================================================================
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# --- 1. GRADLE_USER_HOME：环境变量优先，否则用工作区内默认值 ---
if [ -z "${GRADLE_USER_HOME:-}" ]; then
  export GRADLE_USER_HOME="$ROOT/.gradle-home"
fi
mkdir -p "$GRADLE_USER_HOME"

# --- 2. 定位 Gradle 发行版 ---
GRADLE_VERSION="${NMLITE_GRADLE_VERSION:-9.7.1}"

GRADLE_BIN=""
# 2a. 优先：Gradle 用户目录里已下载/已解压的发行版（--no-daemon 冷启动也走这条）
for c in "$HOME/.gradle/wrapper/dists/gradle-${GRADLE_VERSION}-bin" \
         "$GRADLE_USER_HOME/wrapper/dists/gradle-${GRADLE_VERSION}-bin"; do
  [ -d "$c" ] || continue
  found="$(find "$c" -type f -path "*/bin/gradle" 2>/dev/null | head -1 || true)"
  [ -n "$found" ] && { GRADLE_BIN="$found"; break; }
done

# 2b. 其次：PATH 上的 gradle
if [ -z "$GRADLE_BIN" ] && command -v gradle >/dev/null 2>&1; then
  GRADLE_BIN="$(command -v gradle)"
fi

if [ -z "$GRADLE_BIN" ]; then
  cat >&2 <<EOF
[gradlew] 找不到 Gradle ${GRADLE_VERSION} 发行版。

已查找位置：
  \$HOME/.gradle/wrapper/dists/gradle-${GRADLE_VERSION}-bin
  \$GRADLE_USER_HOME/wrapper/dists/gradle-${GRADLE_VERSION}-bin
  PATH 上的 gradle

处理方式（任选其一）：
  1. 用别的已缓存版本：  NMLITE_GRADLE_VERSION=9.5.1 ./gradlew build
  2. 下载分发包（需联网）：
       curl -L -o /tmp/gradle-${GRADLE_VERSION}-bin.zip \\
         https://services.gradle.org/distributions/gradle-${GRADLE_VERSION}-bin.zip
       mkdir -p "\$HOME/.gradle/wrapper/dists/gradle-${GRADLE_VERSION}-bin/manual"
       unzip -q /tmp/gradle-${GRADLE_VERSION}-bin.zip \\
         -d "\$HOME/.gradle/wrapper/dists/gradle-${GRADLE_VERSION}-bin/manual"
EOF
  exit 1
fi

echo "[gradlew] gradle     = $GRADLE_BIN" >&2
echo "[gradlew] user home  = $GRADLE_USER_HOME" >&2

exec "$GRADLE_BIN" "$@"
