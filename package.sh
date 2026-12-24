#!/usr/bin/env bash
# 一键构建最新产物（绿色版为主）：
#   build/libs/hdsl-web-<版本>.jar                          可 java -jar 直接跑
#   build/jpackage/HDSL-web-<版本>-<os>-<arch>-portable.zip  解压双击即用
#
# 用法：
#   ./package.sh            # 版本取最近的 git tag（去掉 v 前缀），没有则 0.1.0
#   ./package.sh 0.8.0      # 手动指定版本
#
# 前提检查（缺什么直接报错退出，不去猜环境）：
#   - JDK 17+（推荐 21，与 CI 一致）；jpackage/jlink 必须来自完整 JDK，不能是 JRE
#   - Node.js 20+ 与 npm（面板 SPA 由 npm 构建）
#   - zip（打绿色版压缩包）
set -euo pipefail
cd "$(dirname "$0")"

say()  { printf '\n\033[1;36m==> %s\033[0m\n' "$*"; }
fail() { printf '\033[1;31m✗ %s\033[0m\n' "$*" >&2; exit 1; }

# ---------- 前置检查 ----------
say "检查构建环境"

command -v java >/dev/null 2>&1 \
  || fail "找不到 java。请安装 JDK 17+（推荐 21，与 CI 一致）并把它放进 PATH。"
JAVA_RAW=$(java -version 2>&1 | awk -F'"' '/version/ {print $2; exit}')
JAVA_MAJOR=${JAVA_RAW%%.*}
[ "${JAVA_MAJOR:-}" = "1" ] && JAVA_MAJOR=8
if ! [ "${JAVA_MAJOR:-0}" -ge 17 ] 2>/dev/null; then
  fail "JDK ${JAVA_RAW:-未知} 太旧或无法识别；构建需要 17+（推荐 21）。"
fi
for tool in jlink jpackage; do
  command -v "$tool" >/dev/null 2>&1 \
    || fail "缺少 ${tool}。打包需要完整 JDK（不是 JRE）；Debian/Ubuntu 可装 openjdk-21-jdk，Windows 请用 Temurin/Zulu 的 JDK。"
done

command -v node >/dev/null 2>&1 \
  || fail "找不到 node。面板 SPA 构建需要 Node.js 20+ 与 npm。"
command -v npm >/dev/null 2>&1 \
  || fail "找不到 npm（随 Node.js 一起安装）。"
NODE_MAJOR=$(node -v | sed -E 's/^v([0-9]+).*/\1/')
if ! [ "${NODE_MAJOR:-0}" -ge 20 ] 2>/dev/null; then
  fail "Node.js $(node -v) 太旧；构建面板 SPA 需要 20+。"
fi

command -v zip >/dev/null 2>&1 \
  || fail "找不到 zip。绿色版压缩包需要它（Debian/Ubuntu: apt install zip）。"

echo "    java     $JAVA_RAW"
echo "    node     $(node -v) / npm $(npm -v 2>/dev/null || echo '?')"

# ---------- 版本与平台 ----------
VERSION=${1:-$(git describe --tags --abbrev=0 2>/dev/null | sed 's/^v//' || true)}
VERSION=${VERSION:-0.1.0}
case "$(uname -m)" in
  x86_64|amd64)  ARCH=amd64 ;;
  aarch64|arm64) ARCH=arm64 ;;
  *)             ARCH=$(uname -m) ;;
esac
case "$(uname -s)" in
  Linux*)               OS=linux ;;
  Darwin*)              OS=macos ;;
  MINGW*|MSYS*|CYGWIN*) OS=windows ;;
  *)                    OS=$(uname -s | tr '[:upper:]' '[:lower:]') ;;
esac

say "版本 $VERSION（$OS-$ARCH）"

# ---------- 构建 ----------
say "安装前端与 Pi Agent Host 依赖（web/、brands/pi-web/）"
(cd web && npm ci --no-audit --no-fund)
(cd brands/pi-web && npm ci --no-audit --no-fund)
(cd brands/pi-agegr && npm ci --ignore-scripts --no-audit --no-fund)

say "构建 jar（assemble，跳过测试；SPA 与 Pi Host 由 Gradle 调 npm 构建）"
./gradlew --no-daemon assemble -x test -PreleaseVersion="$VERSION"

say "生成绿色版 app-image"
./gradlew --no-daemon jpackageImage -PreleaseVersion="$VERSION"

say "打包绿色版 zip"
ZIP="build/jpackage/HDSL-web-${VERSION}-${OS}-${ARCH}-portable.zip"
rm -f "$ZIP"
# macOS 的 jpackage app-image 是 `HDSL.app`，不是 `HDSL/`——路径写死会让 zip 直接失败。
OUT=build/jpackage/out
if [ -d "$OUT/HDSL" ]; then
  APP=HDSL
elif [ -d "$OUT/HDSL.app" ]; then
  APP=HDSL.app
else
  fail "没有找到 app-image（$OUT/HDSL 或 $OUT/HDSL.app）；jpackageImage 没产出？"
fi
(cd "$OUT" && zip -qr "../HDSL-web-${VERSION}-${OS}-${ARCH}-portable.zip" "$APP")

# ---------- 汇总 ----------
say "完成"
JAR=$(ls -t build/libs/hdsl-web-*.jar 2>/dev/null | grep -v sources | head -1 || true)
[ -n "$JAR" ] && echo "    jar      $JAR"
echo "    绿色版   $ZIP ($(du -h "$ZIP" 2>/dev/null | cut -f1))"
echo
echo "绿色版用法：解压 zip；Windows 双击 HDSL\\HDSL.exe，Linux 运行 HDSL/bin/HDSL，macOS 打开 HDSL.app。"
echo "数据目录就在程序旁边（HDSL/data），删目录即卸载。"