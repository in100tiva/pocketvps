# (Re)creates the DeepSeek Harness and the Cloudflare Tunnel on the phone.
#   $env:OPENROUTER_API_KEY = "..."; $env:TUNNEL_TOKEN = "..."
#   .\deploy\harness\up.ps1 -Phone 192.168.0.50 -PublicHost harness.example.com
# Requires: DOCKER_CONFIG with the X-PocketVPS-Token header, "Allow access over Wi-Fi" on in the app
# (or pvtunnel + -Phone 127.0.0.1), and the dsh-home volume prepared as in README.md.
# Secrets are read from the environment only (e.g. injected by `kh run`), never from arguments.
param(
    [Parameter(Mandatory)] [string] $PublicHost,
    [Parameter(Mandatory)] [string] $Phone,
    [string] $Docker = "docker",
    [switch] $SkipTunnel,
    [switch] $SkipSkills
)
$ErrorActionPreference = "Stop"
if ([string]::IsNullOrWhiteSpace($env:OPENROUTER_API_KEY)) { throw "OPENROUTER_API_KEY is empty" }
if (-not $SkipTunnel -and [string]::IsNullOrWhiteSpace($env:TUNNEL_TOKEN)) { throw "TUNNEL_TOKEN is empty (or pass -SkipTunnel)" }
$env:DOCKER_HOST = "tcp://${Phone}:2375"
$here = $PSScriptRoot

function Invoke-Docker { & $Docker @args; if ($LASTEXITCODE -ne 0) { throw "docker $($args -join ' ') failed" } }

# Config files go into the volume (which already holds dsh's node_modules and Obscura in /root/obscura).
& $Docker rm -f harness 2>$null | Out-Null
Invoke-Docker run -d --name pv-setup -v dsh-home:/root node:24-slim sleep 120 | Out-Null
try {
    Invoke-Docker exec pv-setup mkdir -p /root/.dsh/profiles/web /root/obscura-live
    Invoke-Docker cp "$here\cordis.patch.yml" pv-setup:/root/.dsh/profiles/web/cordis.patch.yml
    Invoke-Docker cp "$here\start-harness.sh" pv-setup:/root/start-harness.sh
    Invoke-Docker cp "$here\pv-runner.sh" pv-setup:/root/pv-runner.sh
    Invoke-Docker cp "$here\obscura-live\proxy.mjs" pv-setup:/root/obscura-live/proxy.mjs
    Invoke-Docker cp "$here\obscura-live\viewer.html" pv-setup:/root/obscura-live/viewer.html
} finally { & $Docker rm -f pv-setup | Out-Null }

# Harness: listens on 127.0.0.1:3080 only; PUBLIC_HOST admits the tunnel's hostname (--public-url / --trusted-host).
Invoke-Docker run -d --name harness --restart always -v dsh-home:/root -e OPENROUTER_API_KEY -e PUBLIC_HOST=$PublicHost node:24-slim sh /root/start-harness.sh | Out-Null

# Default skills (skills.txt) and the always-on reply rules (AGENTS.md).
if (-not $SkipSkills) { & "$here\install-skills.ps1" -Docker $Docker }

# Tunnel: outbound connection to Cloudflare (works behind CGNAT, no router port needed).
if (-not $SkipTunnel) { & "$here\tunnel-up.ps1" -Docker $Docker | Out-Null }

Write-Host "Waiting for the harness (~1 min)..."
for ($i = 0; $i -lt 36; $i++) {
    Start-Sleep 5
    $log = (& $Docker logs --tail 5 harness 2>&1 | Out-String)
    if ($log -match 'dsh web: (https?://\S+)') {
        Write-Host "Ready. Open this once (the token is only needed the first time; then the cookie stays):"
        Write-Host ($Matches[1] -replace 'http://127\.0\.0\.1:3080', "https://$PublicHost")
        exit 0
    }
}
throw "the harness did not print its URL within 3 minutes; see: docker logs harness"
