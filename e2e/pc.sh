#!/bin/bash
# The app for Windows beside the emulator: its engine without its windows, on the same mailbox server (e2e/server.py).
# e2e/PC names the commit of Prime-Tec/Spidergram-Desktop. "pc.sh get" brings it here, "pc.sh run" starts it.
export PATH="$(ls -d /opt/hostedtoolcache/node/24.*/x64/bin 2>/dev/null | sort -V | tail -1):$PATH"
HERE="$(cd "$(dirname "$0")" && pwd)"
if [ "$1" = get ]; then
  git config --global url."https://github.com/".insteadOf "ssh://git@github.com/"
  git config --global --add url."https://github.com/".insteadOf "git@github.com:"
  COMMIT="$(tr -d ' \r\n' < "$(dirname "$0")/PC")"
  git init -q /tmp/pc && cd /tmp/pc && git fetch -q --depth 1 https://github.com/Prime-Tec/Spidergram-Desktop "$COMMIT" && git checkout -q FETCH_HEAD || exit 1
  node "$HERE/pc_stickers.mjs" src/spidergram/runtime/cross.test.ts || exit 1
  npm ci --no-audit --no-fund > /tmp/npm.log 2>&1 || { tail -20 /tmp/npm.log; exit 1; }
  echo "== the app for Windows is ready $(date +%T), node $(node -v), $(git log --oneline -1)"
else
  cd /tmp/pc && SPIDER_CROSS_URL=http://127.0.0.1:8099/ npx vitest run --config vitest.spidergram.config.ts src/spidergram/runtime/cross.test.ts
fi
