#!/usr/bin/env bash
# Fail when a patched laohu build still contains a URL that would leave the panel mount.
#
#   ./integrations/laohu/check-mount-escapes.sh /path/to/laohu-source
#
# The instance is proxied under `/i/<token>/`. laohu's pages live one directory deep, so a
# root-absolute `src="/static/..."`, `fetch('/api/...')` or a hand-built `ws://` URL lands on
# the *panel* instead: static files come back as the SPA shell (200 text/html), and `/api`
# never reaches the instance. The patch strips the leading slash so the runtime `<base>`
# decides; this gate refuses to package a tree where any of them survived.
set -euo pipefail

SOURCE="${1:?usage: check-mount-escapes.sh <laohu-source-dir>}"
if [ ! -d "${SOURCE}" ]; then
  echo "[mount] no laohu source at ${SOURCE}" >&2
  exit 2
fi

cd "${SOURCE}"
fail=0

check() {
  local pattern="$1" advice="$2" hits
  hits=$(grep -rnE "${pattern}" . --include='*.html' --include='*.js' --include='*.css' 2>/dev/null \
    | grep -vE ':[0-9]+:[[:space:]]*(//|/\*|\*)' || true)
  if [ -n "${hits}" ]; then
    echo "[mount] ${advice}" >&2
    echo "${hits}" >&2
    fail=1
  fi
}

check '(src|href)="/static/' \
  'root-absolute /static asset — drop the leading slash so <base> resolves it'
check "fetch\\((['\"\`])/api" \
  "fetch('/api/...') — drop the leading slash so <base> resolves it"
check 'new WebSocket\((["'"'"'`])ws' \
  'hand-built WebSocket URL — build it from location/<base> (2 known sites, patch by hand)'
check 'window\.open\((["'"'"'`])/' \
  'window.open("/...") leaves the mount — make it relative'

if [ "${fail}" -ne 0 ]; then
  echo "[mount] refusing to package: the client can leave /i/<token>/ (see above)" >&2
fi
exit "${fail}"
