#!/bin/sh
# Entrypoint do container `harness` (node:24-slim, volume em /root).
# Sobe a interface web do DeepSeek Harness só em 127.0.0.1:3080; o acesso externo é pelo Cloudflare Tunnel.
set -e
cd /root
export DSH_TELEMETRY_DISABLED=1
[ -n "$OPENROUTER_API_KEY" ] || { echo "OPENROUTER_API_KEY ausente: crie o container com -e OPENROUTER_API_KEY" >&2; exit 1; }
set -- web --no-open --host 127.0.0.1 --port 3080
if [ -n "$PUBLIC_HOST" ]; then
  set -- "$@" --public-url "https://$PUBLIC_HOST/" --trusted-host "$PUBLIC_HOST"
fi
exec /root/node_modules/.bin/dsh "$@"
