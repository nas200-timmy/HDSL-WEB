#!/usr/bin/env bash
# Fail when a patched open-design build still contains a URL that would leave the panel mount.
#
#   ./integrations/open-design/check-mount-escapes.sh /path/to/built-web
#
# open-design's web client is a static Next.js export mounted under `/i/<token>/`. Absolute
# `/_next/...` assets, `fetch('/api/...')` and hand-built sockets all land on the *panel*
# instead of the instance. The patch strips the leading slash; this gate refuses to package
# a tree where any survived, and also requires the storage shim (two instances must not
# share localStorage keys).
set -euo pipefail

SOURCE="${1:?usage: check-mount-escapes.sh <built-web-dir>}"
if [ ! -d "${SOURCE}" ]; then
  echo "[mount] no built web tree at ${SOURCE}" >&2
  exit 2
fi

cd "${SOURCE}"
fail=0

check() {
  local pattern="$1" advice="$2" hits
  hits=$(grep -rnE "${pattern}" . --include='*.html' --include='*.js' 2>/dev/null \
    | grep -vE ':[0-9]+:[[:space:]]*(//|/\*|\*)' || true)
  if [ -n "${hits}" ]; then
    echo "[mount] ${advice}" >&2
    echo "${hits}" | head -20 >&2
    fail=1
  fi
}

check '(src|href)="/_next/' \
  'root-absolute /_next asset — drop the leading slash so <base> resolves it'
check "fetch\\((['\"\`])/api" \
  "fetch('/api/...') — drop the leading slash so <base> resolves it"
check '(src|href)="/' \
  'root-absolute asset — drop the leading slash so <base> resolves it'
check 'new WebSocket\((["'"'"'`])ws' \
  'hand-built WebSocket URL — build it from location/<base>'

# The storage shim namespaces every key by <brand>:<mount>:; without it two instances
# overwrite each other's login state and drafts (docs/image-instance.md T3.4).
if ! grep -rqs 'hdsl-storage-shim' . --include='*.html'; then
  echo "[mount] storage shim missing: inject the Storage.prototype prefix script into index.html" >&2
  fail=1
fi

if [ "${fail}" -ne 0 ]; then
  echo "[mount] refusing to package: the client can leave /i/<token>/ (see above)" >&2
fi
exit "${fail}"
