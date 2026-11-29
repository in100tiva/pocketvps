# (Re)creates the `tunnel` container (cloudflared) on the phone from $env:TUNNEL_TOKEN.
# Accepts the bare token ("eyJ...") or the whole command copied from the Cloudflare dashboard
# ("cloudflared service install eyJ..."): only the last word is used. Never prints the value.
#   $env:TUNNEL_TOKEN = "..."; .\deploy\harness\tunnel-up.ps1
param([string] $Docker = "docker")
$ErrorActionPreference = "Stop"
$raw = $env:TUNNEL_TOKEN
if ([string]::IsNullOrWhiteSpace($raw)) { throw "TUNNEL_TOKEN is empty" }
$env:TUNNEL_TOKEN = ($raw.Trim() -split '\s+')[-1]
if (-not $env:TUNNEL_TOKEN.StartsWith("eyJ")) { throw "TUNNEL_TOKEN does not end with a tunnel token (eyJ...)" }
& $Docker rm -f tunnel 2>$null | Out-Null
& $Docker run -d --name tunnel --restart always -e TUNNEL_TOKEN cloudflare/cloudflared:latest tunnel --no-autoupdate run
if ($LASTEXITCODE -ne 0) { throw "docker run failed" }
