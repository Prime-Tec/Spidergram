#!/usr/bin/env bash
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
root="$(cd "$here/../.." && pwd)"
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
javac --release 8 -d "$out" \
    "$root/TMessagesProj/src/main/java/org/telegram/messenger/spidergram/SpiderMusicQueue.java" \
    "$root/TMessagesProj/src/main/java/org/telegram/messenger/spidergram/SpiderMusicPrefetchBudget.java" \
    "$here/SpiderMusicQueueTest.java" "$here/SpiderMusicPrefetchBudgetTest.java"
java -cp "$out" org.telegram.messenger.spidergram.SpiderMusicQueueTest
java -cp "$out" org.telegram.messenger.spidergram.SpiderMusicPrefetchBudgetTest
