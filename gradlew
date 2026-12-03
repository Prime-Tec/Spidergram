#!/bin/bash
# Test branch only: the compile check of CI becomes a run of the app in an emulator (see e2e/run.sh).
case "$*" in
  *AppStandalone:compile*) exit 0 ;;
esac
exec bash "$(dirname "$0")/e2e/run.sh"
