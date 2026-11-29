#!/bin/sh
# PocketVPS sandbox runner for DeepSeek Harness (dsh-sandbox-local `runnerCommand`).
# dsh calls: pv-runner.sh <bwrap profile args...> -- <command...>
# Landlock/bwrap don't exist under proot on Android, so the boundary is the container itself
# (its own rootfs). This runner drops the bwrap profile and runs the command unconfined inside it.
while [ $# -gt 0 ] && [ "$1" != "--" ]; do shift; done
if [ "$1" != "--" ]; then echo "pv-runner: argv sem separador --" >&2; exit 125; fi
shift
exec "$@"
