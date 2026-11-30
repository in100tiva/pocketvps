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
$image = "cloudflare/cloudflared:latest"
& $Docker pull -q $image | Out-Null
if ($LASTEXITCODE -ne 0) { throw "docker pull failed" }
& $Docker rm -f tunnel 2>$null | Out-Null

# cloudflared can hang before connecting (seen right after the app was reinstalled) without exiting,
# so the restart policy alone never fires. The healthcheck asks its /ready endpoint; the
# pocketvps.autoheal label makes PocketVPS restart it once that check turns unhealthy.
# The image has no /bin/sh and `docker run --health-cmd` always wraps the command in a shell, so the
# container is created through the Engine API with an exec-form ("CMD") healthcheck instead.
if ($env:DOCKER_HOST -notmatch '^tcp://') { throw "set DOCKER_HOST=tcp://<phone>:2375 (see the main README)" }
$cfg = Join-Path ($(if ($env:DOCKER_CONFIG) { $env:DOCKER_CONFIG } else { Join-Path $HOME ".docker" })) "config.json"
$headers = @{}
(Get-Content $cfg -Raw | ConvertFrom-Json).HttpHeaders.psobject.Properties | ForEach-Object { $headers[$_.Name] = $_.Value }
$metrics = "127.0.0.1:20241"
$body = @{
    Image = $image
    Cmd = @("tunnel", "--no-autoupdate", "--metrics", $metrics, "run")
    Env = @("TUNNEL_TOKEN=$env:TUNNEL_TOKEN")
    Labels = @{ "pocketvps.autoheal" = "true" }
    Healthcheck = @{ Test = @("CMD", "cloudflared", "tunnel", "--metrics", $metrics, "ready")
                     Interval = 15e9; Retries = 3; StartPeriod = 30e9 }  # a hang costs ~1 min of downtime
    HostConfig = @{ RestartPolicy = @{ Name = "always" } }
} | ConvertTo-Json -Depth 5
$api = ($env:DOCKER_HOST -replace '^tcp://', 'http://').TrimEnd('/')
Invoke-RestMethod -Method Post "$api/containers/create?name=tunnel" -Headers $headers -ContentType "application/json" -Body $body | Out-Null
& $Docker start tunnel | Out-Null
if ($LASTEXITCODE -ne 0) { throw "docker start failed" }
