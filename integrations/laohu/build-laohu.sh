#!/usr/bin/env bash
# Build the patched laohu client that ships in the panel jar.
#
#   ./integrations/laohu/build-laohu.sh <version>
#
# Needs curl, unzip, zip and network access to codeload.github.com. Output:
#   src/main/resources/laohu/laohu-<version>.zip
#
# The patch is mechanical (docs/image-instance.md T2.3): root-absolute /static and /api
# references lose their leading slash so the panel-injected <base> resolves them inside the
# mount. Anything the sed pass cannot prove safe is caught by check-mount-escapes.sh, which
# fails the build instead of shipping a white screen.
set -euo pipefail

VERSION="${1:?usage: build-laohu.sh <laohu-version>}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WORK="${LAOHU_BUILD_DIR:-$(mktemp -d)}"
SOURCE="${WORK}/laohu-creative-studio-${VERSION}"
OUT="${ROOT}/src/main/resources/laohu/laohu-${VERSION}.zip"

mkdir -p "${ROOT}/src/main/resources/laohu"
if [ ! -d "${SOURCE}" ]; then
  echo "[laohu] downloading laohu-creative-studio ${VERSION}"
  mkdir -p "${WORK}"
  curl -fsSL "https://codeload.github.com/LaohuAD/laohu-creative-studio/zip/refs/tags/v${VERSION}" \
    -o "${WORK}/laohu.zip"
  unzip -q "${WORK}/laohu.zip" -d "${WORK}"
fi

# Optional hand patches (the two WebSocket sites, anything sed cannot prove).
for patch in "${ROOT}/integrations/laohu/patches/"*.patch; do
  [ -e "${patch}" ] || continue
  echo "[laohu] applying ${patch##*/}"
  (cd "${SOURCE}" && patch -p1 < "${patch}")
done

echo "[laohu] stripping leading slashes from /static and /api references"
find "${SOURCE}" \( -name '*.html' -o -name '*.js' \) -print0 \
  | xargs -0 sed -i -E \
      -e 's|(src\|href)="/static/|\1="static/|g' \
      -e "s|fetch\\((['\"\\\`])/api|fetch(\\1api|g"

echo "[laohu] checking for URLs that would leave the panel mount"
"${ROOT}/integrations/laohu/check-mount-escapes.sh" "${SOURCE}"

echo "[laohu] writing patch manifest"
cat > "${SOURCE}/hdsl-patch.json" <<EOF
{"brand":"laohu","version":"${VERSION}","patch":"strip-leading-slash","builtAt":"$(date -u +%Y-%m-%dT%H:%M:%SZ)"}
EOF

echo "[laohu] packaging ${OUT}"
rm -f "${OUT}"
(cd "${SOURCE}" && zip -qr "${OUT}" .)
echo "[laohu] done: ${OUT}"
