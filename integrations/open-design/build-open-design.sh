#!/usr/bin/env bash
# Build the patched open-design web client that ships in the panel jar.
#
#   ./integrations/open-design/build-open-design.sh <version>
#
# Needs Node 24+, pnpm, curl, unzip, zip and network access. Output:
#   src/main/resources/open-design/open-design-<version>.zip
#
# Upstream ships only macOS/Windows installers, so the Linux web client is built from the
# tag's source. The patch (docs/image-instance.md T3.3/T3.4) strips leading slashes from
# /_next, /api and asset references and injects the Storage.prototype namespace shim into
# index.html; check-mount-escapes.sh refuses to package a tree where either is missing.
set -euo pipefail

VERSION="${1:?usage: build-open-design.sh <open-design-version>}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WORK="${OPEN_DESIGN_BUILD_DIR:-$(mktemp -d)}"
SOURCE="${WORK}/open-design-${VERSION}"
OUT="${ROOT}/src/main/resources/open-design/open-design-${VERSION}.zip"
BUILD_CMD="${HDSL_OPEN_DESIGN_BUILD:-pnpm --filter '@open-design/daemon...' --filter '@open-design/web...' build}"

mkdir -p "${ROOT}/src/main/resources/open-design"
if [ ! -d "${SOURCE}" ]; then
  echo "[open-design] downloading open-design ${VERSION}"
  mkdir -p "${WORK}"
  curl -fsSL "https://codeload.github.com/nexu-io/open-design/zip/refs/tags/open-design-v${VERSION}" \
    -o "${WORK}/open-design.zip"
  unzip -q "${WORK}/open-design.zip" -d "${WORK}"
  # GitHub names the archive's root after the **ref** (`open-design-open-design-v0.27.2`), not after
  # the repo, so the directory this script expects does not exist until the root is renamed.
  if [ ! -d "${SOURCE}" ]; then
    inner="$(find "${WORK}" -maxdepth 1 -mindepth 1 -type d | head -1)"
    if [ -n "${inner}" ]; then
      mv "${inner}" "${SOURCE}"
    fi
  fi
fi

for patch in "${ROOT}/integrations/open-design/patches/"*.patch; do
  [ -e "${patch}" ] || continue
  echo "[open-design] applying ${patch##*/}"
  (cd "${SOURCE}" && patch -p1 < "${patch}")
done

echo "[open-design] installing dependencies (this is the heavy step)"
(cd "${SOURCE}" && pnpm install)

echo "[open-design] building (${BUILD_CMD})"
(cd "${SOURCE}" && sh -c "${BUILD_CMD}")

# The static export is wherever the build put it; HDSL_OPEN_DESIGN_WEB overrides the guess.
WEB="${HDSL_OPEN_DESIGN_WEB:-}"
if [ -z "${WEB}" ]; then
  for candidate in apps/web/out apps/web/dist apps/web/build out dist; do
    if [ -d "${SOURCE}/${candidate}" ]; then WEB="${SOURCE}/${candidate}"; break; fi
  done
fi
if [ -z "${WEB}" ] || [ ! -d "${WEB}" ]; then
  echo "[open-design] cannot find the static export; set HDSL_OPEN_DESIGN_WEB" >&2
  exit 2
fi

# Source maps are development-only and are ~half the export size; the panel
# serves the production app, not Next.js devtools.
find "${WEB}" -name '*.map' -delete

echo "[open-design] stripping leading slashes in ${WEB}"
find "${WEB}" \( -name '*.html' -o -name '*.js' \) -print0 \
  | xargs -0 sed -i -E \
      -e 's|(src\|href)="/_next/|\1="_next/|g' \
      -e 's|(src\|href)="/|\1="|g' \
      -e "s|fetch\\((['\"\\\`])/api|fetch(\\1api|g"

echo "[open-design] injecting the storage namespace shim"
find "${WEB}" -name 'index.html' -print0 | while IFS= read -r -d '' page; do
  grep -q 'hdsl-storage-shim' "${page}" && continue
  sed -i 's|</head>|<script>/* hdsl-storage-shim */(function(){var p="open-design:"+location.pathname.split("/").slice(0,3).join("/")+":";var g=Storage.prototype;["getItem","setItem","removeItem","key"].forEach(function(m){var o=g[m];g[m]=function(k){return o.call(this,p+(k==null?"":k),m==="setItem"?arguments[1]:undefined)}});var c=g.clear;g.clear=function(){var keep={};for(var i=0;i<this.length;i++){var k=this.key(i);if(k&&k.indexOf(p)!==0)keep[k]=this.getItem(k)}c.call(this);for(var k in keep)c.call(this),this.setItem(k,keep[k])}})();</script></head>|' "${page}"
done

echo "[open-design] checking for URLs that would leave the panel mount"
"${ROOT}/integrations/open-design/check-mount-escapes.sh" "${WEB}"

echo "[open-design] writing patch manifest"
cat > "${WEB}/hdsl-patch.json" <<EOF
{"brand":"open-design","version":"${VERSION}","patch":"strip-leading-slash+storage-shim","builtAt":"$(date -u +%Y-%m-%dT%H:%M:%SZ)"}
EOF

echo "[open-design] packaging ${OUT}"
rm -f "${OUT}"
(cd "${WEB}" && zip -qr "${OUT}" .)
echo "[open-design] done: ${OUT}"
